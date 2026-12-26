import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { Script } from "node:vm";
import {
	createMediaReader,
	patchDemuxWorker,
} from "../tapswoop-upstream/androidDemuxRead.mjs";

const MiB = 1024 * 1024;
const ORIGIN = "http://127.0.0.1:43123";
const MEDIA_URL = `${ORIGIN}/media/clip.mp4?token=first`;
const WORKER_LITERAL = /"(KGZ1bmN0aW9u[A-Za-z0-9+/=]+)"/g;
const INSTALLED_WEB_DEMUXER = new URL(
	"../tapswoop-upstream/node_modules/web-demuxer/dist/web-demuxer.js",
	import.meta.url,
);

function byteAt(index) {
	return (index * 31 + (index >>> 8) + 17) & 0xff;
}

function patternBytes(start, length) {
	const bytes = new Uint8Array(length);
	for (let index = 0; index < length; index += 1) {
		bytes[index] = byteAt(start + index);
	}
	return bytes;
}

function assertBytes(actual, start, length, message) {
	assert.ok(actual instanceof ArrayBuffer, message ?? "expected an ArrayBuffer");
	assert.deepEqual(new Uint8Array(actual), patternBytes(start, length), message);
}

function installFakeXhr(t, handle) {
	const requests = [];
	const previousXhr = globalThis.XMLHttpRequest;

	class FakeXMLHttpRequest {
		constructor() {
			this.requestHeaders = new Map();
			this.responseHeaders = new Map();
			this.response = null;
			this.responseType = "";
			this.status = 0;
			this.readyState = 0;
		}

		open(method, url, async) {
			this.method = method;
			this.url = url;
			this.async = async;
			this.readyState = 1;
		}

		setRequestHeader(name, value) {
			assert.equal(this.readyState, 1, "setRequestHeader before open");
			const key = String(name).toLowerCase();
			const previous = this.requestHeaders.get(key);
			this.requestHeaders.set(
				key,
				previous === undefined ? String(value) : `${previous}, ${value}`,
			);
		}

		send() {
			assert.equal(this.readyState, 1, "send before open");
			assert.equal(this.method, "GET");
			assert.equal(this.async, false, "XHR must be synchronous");
			assert.equal(this.responseType, "arraybuffer");

			const range = this.requestHeaders.get("range");
			const match = /^bytes=(\d+)-(\d+)$/.exec(range ?? "");
			assert.ok(match, `expected one byte Range header, got: ${range}`);
			const start = Number(match[1]);
			const end = Number(match[2]);
			assert.ok(end >= start, `invalid byte Range: ${range}`);

			const request = {
				method: this.method,
				url: this.url,
				async: this.async,
				range,
				start,
				end,
				responseType: this.responseType,
			};
			requests.push(request);

			const reply = handle(request, requests.length - 1);
			this.status = reply.status ?? 206;
			this.response = reply.response ?? null;
			this.responseHeaders = new Map(
				Object.entries(reply.headers ?? {}).map(([name, value]) => [
					name.toLowerCase(),
					value,
				]),
			);
			this.readyState = 4;
		}

		getResponseHeader(name) {
			return this.responseHeaders.get(String(name).toLowerCase()) ?? null;
		}
	}

	globalThis.XMLHttpRequest = FakeXMLHttpRequest;
	t.after(() => {
		if (previousXhr === undefined) delete globalThis.XMLHttpRequest;
		else globalThis.XMLHttpRequest = previousXhr;
	});
	return { requests };
}

function rangeResponse(size, request, overrides = {}) {
	const {
		status = 206,
		contentRange = `bytes ${request.start}-${request.end}/${size}`,
		bodyStart = request.start,
		bodyLength = request.end - request.start + 1,
	} = overrides;
	const headers = {};
	if (contentRange !== null) headers["Content-Range"] = contentRange;
	return {
		status,
		headers,
		response: patternBytes(bodyStart, bodyLength).buffer,
	};
}

function unexpectedFallback(...args) {
	throw new Error(`Unexpected fallback read: ${args.join(", ")}`);
}

function workerLiterals(bundle) {
	return [...bundle.matchAll(WORKER_LITERAL)].map(match => match[0]);
}

function decodeWorker(literal) {
	return Buffer.from(JSON.parse(literal), "base64").toString("utf8");
}

function encodeWorker(source) {
	return JSON.stringify(Buffer.from(source, "utf8").toString("base64"));
}

test("reads across 1 MiB boundaries and reuses cached blocks", t => {
	const size = 3 * MiB + 1234;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request));
	const reader = createMediaReader(unexpectedFallback, ORIGIN);

	assertBytes(reader(MEDIA_URL, 0, 16, size), 0, 16);
	assert.equal(requests.length, 1);
	assert.equal(requests[0].range, `bytes=0-${MiB - 1}`);

	assertBytes(reader(MEDIA_URL, 500, 24, size), 500, 24);
	assert.equal(requests.length, 1, "same block should reuse the cache");

	assertBytes(reader(MEDIA_URL, MiB - 5, 10, size), MiB - 5, 10);
	assert.equal(requests.length, 2, "crossing a boundary should fetch only the next block");
	assert.equal(requests[1].range, `bytes=${MiB}-${2 * MiB - 1}`);

	assertBytes(reader(MEDIA_URL, MiB, 8, size), MiB, 8);
	assertBytes(reader(MEDIA_URL, MiB + 123, 40, size), MiB + 123, 40);
	assert.equal(requests.length, 2, "starts on and inside the cached boundary block should reuse it");

	assertBytes(reader(MEDIA_URL, 2 * MiB - 3, 9, size), 2 * MiB - 3, 9);
	assert.equal(requests.length, 3);
	assert.equal(requests[2].range, `bytes=${2 * MiB}-${3 * MiB - 1}`);

	assertBytes(reader(MEDIA_URL, 2 * MiB, 6, size), 2 * MiB, 6);
	assert.equal(requests.length, 3);
	assert.ok(requests.every(request => request.url === MEDIA_URL));
});

test("seeks read the right block and reuse cached blocks", t => {
	const size = 3 * MiB + 99;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request));
	const reader = createMediaReader(unexpectedFallback, ORIGIN);

	const middle = 2 * MiB + 12345;
	assertBytes(reader(MEDIA_URL, middle, 37, size), middle, 37);
	assert.deepEqual(requests.map(request => request.range), [
		`bytes=${2 * MiB}-${3 * MiB - 1}`,
	]);

	assertBytes(reader(MEDIA_URL, 2 * MiB + 10, 25, size), 2 * MiB + 10, 25);
	assert.equal(requests.length, 1, "backward seek within a cached block should not refetch");

	const tail = 3 * MiB + 20;
	assertBytes(reader(MEDIA_URL, tail, 30, size), tail, 30);
	assert.equal(requests.length, 2);
	assert.equal(requests[1].range, `bytes=${3 * MiB}-${size - 1}`);

	const crossingBack = 2 * MiB - 4;
	assertBytes(reader(MEDIA_URL, crossingBack, 8, size), crossingBack, 8);
	assert.equal(requests.length, 3, "backward boundary seek should fetch block 1 and reuse block 2");
	assert.equal(requests[2].range, `bytes=${MiB}-${2 * MiB - 1}`);

	assertBytes(reader(MEDIA_URL, 17, 9, size), 17, 9);
	assert.equal(requests.length, 4);
	assert.equal(requests[3].range, `bytes=0-${MiB - 1}`);
});

test("clamps reads at EOF and handles the short final block", t => {
	const size = 2 * MiB + 37;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request));
	const reader = createMediaReader(unexpectedFallback, ORIGIN);

	const tailStart = size - 10;
	assertBytes(reader(MEDIA_URL, tailStart, 10, size), tailStart, 10);
	assert.equal(requests.length, 1);
	assert.equal(requests[0].range, `bytes=${2 * MiB}-${size - 1}`);

	const nearEnd = size - 7;
	assertBytes(reader(MEDIA_URL, nearEnd, 64, size), nearEnd, 7);
	assert.equal(requests.length, 1, "the short final block should remain cached");

	assertBytes(reader(MEDIA_URL, size - 1, 1, size), size - 1, 1);
	assert.equal(requests.length, 1);

	for (const position of [size, size + 1, size + MiB]) {
		const result = reader(MEDIA_URL, position, 16, size);
		assertBytes(result, 0, 0);
	}
	assert.equal(requests.length, 1, "EOF reads should not issue range requests");
});

test("bounds the block cache to eight least-recently-used blocks", t => {
	const size = 10 * MiB + 11;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request));
	const reader = createMediaReader(unexpectedFallback, ORIGIN);

	for (let block = 0; block < 8; block += 1) {
		const position = block * MiB + 3;
		assertBytes(reader(MEDIA_URL, position, 1, size), position, 1);
	}
	assert.equal(requests.length, 8);

	assertBytes(reader(MEDIA_URL, 5, 1, size), 5, 1);
	assert.equal(requests.length, 8, "touching block 0 should refresh its cache entry");

	const block8 = 8 * MiB + 3;
	assertBytes(reader(MEDIA_URL, block8, 1, size), block8, 1);
	assert.equal(requests.length, 9);
	assert.equal(requests[8].range, `bytes=${8 * MiB}-${9 * MiB - 1}`);

	assertBytes(reader(MEDIA_URL, 9, 1, size), 9, 1);
	assert.equal(requests.length, 9, "the touched block 0 should survive block 8 insertion");

	const block1 = MiB + 4;
	assertBytes(reader(MEDIA_URL, block1, 1, size), block1, 1);
	assert.equal(requests.length, 10, "block 1 should have been evicted");
	assert.equal(requests[9].range, `bytes=${MiB}-${2 * MiB - 1}`);

	const block2 = 2 * MiB + 6;
	assertBytes(reader(MEDIA_URL, block2, 1, size), block2, 1);
	assert.equal(requests.length, 11, "inserting block 1 should evict least-recent block 2");
});

test("invalidates cached blocks on URL, token, and file-size changes", t => {
	const size = 2 * MiB + 5;
	let activeSize = size;
	const { requests } = installFakeXhr(t, request => rangeResponse(activeSize, request));
	const reader = createMediaReader(unexpectedFallback, ORIGIN);
	const tokenOne = `${ORIGIN}/media/clip.mp4?token=one`;
	const tokenTwo = `${ORIGIN}/media/clip.mp4?token=two`;
	const otherMedia = `${ORIGIN}/media/other.mp4?token=two`;

	assertBytes(reader(tokenOne, 0, 12, size), 0, 12);
	assertBytes(reader(tokenOne, 20, 12, size), 20, 12);
	assert.equal(requests.length, 1);

	assertBytes(reader(tokenTwo, 0, 12, size), 0, 12);
	assert.equal(requests.length, 2, "a rotated token should invalidate cached blocks");
	assert.equal(requests[1].url, tokenTwo);
	assert.equal(requests[1].range, `bytes=0-${MiB - 1}`);

	assertBytes(reader(tokenOne, 0, 12, size), 0, 12);
	assert.equal(requests.length, 3, "switching back to the old URL should fetch again");
	assert.equal(requests[2].url, tokenOne);

	assertBytes(reader(otherMedia, 0, 12, size), 0, 12);
	assert.equal(requests.length, 4);
	assert.equal(requests[3].url, otherMedia);

	const grownSize = size + MiB;
	activeSize = grownSize;
	assertBytes(reader(otherMedia, 0, 12, grownSize), 0, 12);
	assert.equal(requests.length, 5, "a file-size change should invalidate the cache");
	assert.equal(requests[4].url, otherMedia);
	assert.equal(requests[4].range, `bytes=0-${MiB - 1}`);
});

test("rejects non-206 status and bad or missing Content-Range", t => {
	const size = 2 * MiB;
	const cases = [
		{
			name: "wrong total size",
			options: { contentRange: `bytes 0-${MiB - 1}/${size + 7}` },
		},
		{
			name: "shifted range",
			options: { contentRange: `bytes 0-${MiB - 2}/${size}` },
		},
		{
			name: "missing Content-Range",
			options: { contentRange: null },
		},
		{
			name: "HTTP 200 instead of 206",
			options: { status: 200 },
		},
	];
	let selected = cases[0].options;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request, selected));

	for (const scenario of cases) {
		selected = scenario.options;
		const reader = createMediaReader(unexpectedFallback, ORIGIN);
		assert.throws(
			() => reader(MEDIA_URL, 0, 16, size),
			/Incomplete local media range/,
			scenario.name,
		);
	}
	assert.equal(requests.length, cases.length);
});

test("rejects a truncated range response without caching it", t => {
	const size = 2 * MiB;
	const { requests } = installFakeXhr(t, (request, index) => {
		if (index === 0) {
			return rangeResponse(size, request, {
				bodyLength: request.end - request.start,
			});
		}
		return rangeResponse(size, request);
	});
	const reader = createMediaReader(unexpectedFallback, ORIGIN);

	assert.throws(
		() => reader(MEDIA_URL, 0, 32, size),
		/Incomplete local media range/,
	);
	assert.equal(requests.length, 1);

	assertBytes(reader(MEDIA_URL, 0, 32, size), 0, 32);
	assert.equal(requests.length, 2, "the failed block should be fetched again");
});

test("bypasses other hosts, origins, paths, and blob URLs", t => {
	const size = 2 * MiB;
	const { requests } = installFakeXhr(t, request => rangeResponse(size, request));
	const fallbackCalls = [];
	const fallbackResult = { fallback: true };
	const reader = createMediaReader((url, position, length) => {
		fallbackCalls.push([url, position, length]);
		return fallbackResult;
	}, ORIGIN);

	assertBytes(reader(MEDIA_URL, 0, 8, size), 0, 8);
	assert.equal(requests.length, 1);

	const bypass = [
		["other hostname", "http://localhost:43123/media/clip.mp4", size],
		["other host", "http://127.0.0.2:43123/media/clip.mp4", size],
		["hostname lookalike", "http://127.0.0.1.evil.test:43123/media/clip.mp4", size],
		["other port", "http://127.0.0.1:43124/media/clip.mp4", size],
		["other origin scheme", "https://example.com/media/clip.mp4", size],
		["non-media path", `${ORIGIN}/assets/clip.mp4`, size],
		["lookalike media path", `${ORIGIN}/media-archive/clip.mp4`, size],
		["blob URL with local-looking origin", `blob:${ORIGIN}/e7f1c3`, size],
		["file URL", "file:///clip.mp4", size],
	];
	for (const [, url, fileSize] of bypass) {
		assert.strictEqual(reader(url, 7, 11, fileSize), fallbackResult, url);
	}
	assert.deepEqual(
		fallbackCalls,
		bypass.map(([, url]) => [url, 7, 11]),
	);
	assert.equal(requests.length, 1, "bypassed URLs must not use the local XHR path");

	assertBytes(reader(MEDIA_URL, 0, 8, size), 0, 8);
	assert.equal(requests.length, 2, "returning to local media should fetch again");
});

test("patches installed web-demuxer JS so bundle and worker both parse", async () => {
	const original = readFileSync(INSTALLED_WEB_DEMUXER, "utf8");
	const originalLiterals = workerLiterals(original);
	assert.equal(originalLiterals.length, 1, "expected exactly one embedded worker in the installed bundle");
	const originalWorker = decodeWorker(originalLiterals[0]);

	const patched = patchDemuxWorker(original);
	assert.notEqual(patched, original);

	const patchedLiterals = workerLiterals(patched);
	assert.equal(patchedLiterals.length, 1);
	assert.equal(
		patched.replace(patchedLiterals[0], () => originalLiterals[0]),
		original,
		"only the embedded worker should change",
	);

	const bundle = await import(
		`data:text/javascript;base64,${Buffer.from(patched, "utf8").toString("base64")}`
	);
	assert.equal(typeof bundle.WebDemuxer, "function");

	const worker = decodeWorker(patchedLiterals[0]);
	assert.doesNotThrow(() => new Script(worker, { filename: "web-demuxer-worker.js" }));
	assert.equal(
		worker.split("at(()=>readMedia(c,u,l,a.node.size))").length - 1,
		1,
		"WORKERFS read should call the caching reader once",
	);
	assert.equal(worker.includes("at(()=>Ta(c,u,l))"), false);
	assert.equal(
		originalWorker.split("at(()=>Ta(c,u,l))").length - 1,
		1,
	);
	assert.ok(worker.includes("const readMedia=(function createMediaReader(readOriginal, origin) {"));
	assert.ok(worker.includes(")(Ta,self.location.origin);class pe{constructor(r){"));
});

test("guards upstream drift in the embedded web-demuxer worker", () => {
	const original = readFileSync(INSTALLED_WEB_DEMUXER, "utf8");
	const [literal] = workerLiterals(original);
	const worker = decodeWorker(literal);

	assert.throws(
		() => patchDemuxWorker("export const notDemuxer = 1;"),
		/Expected one embedded web-demuxer worker/,
	);
	assert.throws(
		() => patchDemuxWorker(`${original}\nconst duplicateWorker = ${literal};\n`),
		/Expected one embedded web-demuxer worker/,
	);

	const replaceWorker = source => {
		assert.notEqual(source, worker);
		return original.replace(literal, () => encodeWorker(source));
	};

	const driftCases = [
		{
			name: "mount marker",
			from: "class pe{constructor(r){",
			to: "class pe{constructor(r) {",
		},
		{
			name: "WORKERFS read call",
			from: "at(()=>Ta(c,u,l))",
			to: "at(()=>Ta(c,u,l+0))",
		},
		{
			name: "Ta XHR definition",
			from: "function Ta(e,r,t){const n=new XMLHttpRequest",
			to: "function Ta(e,r,t){const n = new XMLHttpRequest",
		},
		{
			name: "EOF guard",
			from: "u>=a.node.size",
			to: "u>a.node.size",
		},
	];

	for (const scenario of driftCases) {
		assert.equal(
			worker.split(scenario.from).length - 1,
			1,
			`expected one ${scenario.name} marker in the installed worker`,
		);
		const changed = worker.replace(scenario.from, scenario.to);
		assert.notEqual(changed, worker);
		assert.throws(
			() => patchDemuxWorker(replaceWorker(changed)),
			/Recheck web-demuxer WORKERFS after upgrading/,
			scenario.name,
		);
	}
});
