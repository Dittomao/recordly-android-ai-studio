import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import vm from "node:vm";

const source = readFileSync(new URL("./bridge.js", import.meta.url), "utf8");

function createBridge({ handleNative, fetch, token, getSync, subscribe, globals, epoch } = {}) {
	const calls = [];
	const logs = [];
	const storage = new Map();
	const window = {
		__tapswoopPlatform: "win32",
		addEventListener() {},
		__tapswoopNative: {
			invoke(id, method, argsJson) {
				const args = JSON.parse(argsJson);
				calls.push({ id, method, args });
				Promise.resolve()
					.then(() => handleNative(method, args))
					.then(
						(result) => window.__tapswoopNativeResolve(id, JSON.stringify(result)),
						(error) => window.__tapswoopNativeReject(id, error && error.message ? error.message : String(error)),
					);
			},
			getSync(method, argsJson) {
				if (getSync) return getSync(method, argsJson);
				if (method === "getBridgeToken" && token) return JSON.stringify(token);
				return "null";
			},
			subscribe(channel) {
				if (subscribe) subscribe(channel);
			},
		},
	};
	if (epoch !== undefined) window.__tapswoopBridgeEpoch = epoch;
	if (!handleNative) delete window.__tapswoopNative;
	vm.runInNewContext(source, {
		window,
		location: { origin: "http://127.0.0.1:41234" },
		localStorage: {
			getItem: (key) => storage.get(key) ?? null,
			setItem: (key, value) => storage.set(key, value),
			removeItem: (key) => storage.delete(key),
		},
		fetch,
		console: {
			warn: (...args) => logs.push(args),
			error: (...args) => logs.push(args),
		},
		ArrayBuffer,
		Uint8Array,
		...(globals || {}),
	});
	return { api: window.electronAPI, calls, window, logs };
}

function fakeTimers() {
	let next = 0;
	const active = new Map();
	const cleared = [];
	return {
		setTimeout(callback, ms) {
			const id = ++next;
			active.set(id, { callback, ms });
			return id;
		},
		clearTimeout(id) {
			cleared.push(id);
			active.delete(id);
		},
		active,
		cleared,
	};
}

test("the browser export card can use its own filename without a native suggestion", async () => {
	const { api } = createBridge({});
	assert.equal(await api.suggestExportFileName("take.mp4"), null);
});

test("export chunks reach the HTTP byte channel without JSON serialization", async () => {
	const posts = [];
	const { api, calls } = createBridge({
		handleNative: () => { throw new Error("binary call crossed the JSON bridge"); },
		fetch: async (url, options) => {
			posts.push({ url, options });
			return { status: 200, json: async () => ({ success: true }) };
		},
	});
	const sourceBytes = new Uint8Array([99, 1, 2, 3, 99]);
	const result = await api.writeExportStreamChunk("stream id", 17, sourceBytes.subarray(1, 4));
	assert.equal(result.success, true);
	assert.deepEqual(calls, []);
	assert.equal(posts[0].url, "/__tapswoop/export?stream=stream%20id&offset=17");
	assert.equal(posts[0].options.method, "POST");
	assert.deepEqual([...posts[0].options.body], [1, 2, 3]);
});

test("export chunks carry the loopback token when native is present", async () => {
	const posts = [];
	const { api } = createBridge({
		token: "abc123",
		handleNative: () => { throw new Error("binary call crossed the JSON bridge"); },
		fetch: async (url, options) => {
			posts.push({ url, options });
			return { status: 200, json: async () => ({ success: true }) };
		},
	});
	await api.writeExportStreamChunk("s", 0, new Uint8Array([1]));
	assert.equal(posts[0].url, "/__tapswoop/export?stream=s&offset=0&token=abc123");
});

test("whole-buffer saves open, upload, close, and finalize", async () => {
	const posts = [];
	const { api, calls } = createBridge({
		handleNative: (method) => {
			if (method === "openExportStream") {
				return { success: true, streamId: "s1", tempPath: "/tmp/s1.mp4" };
			}
			if (method === "closeExportStream") {
				return { success: true, tempPath: "/tmp/s1.mp4" };
			}
			if (method === "finalizeExportedVideo") {
				return { success: true, path: "/exports/movie.mp4" };
			}
			throw new Error(`unexpected method: ${method}`);
		},
		fetch: async (url, options) => {
			posts.push({ url, options });
			return { status: 200, json: async () => ({ success: true }) };
		},
	});
	const result = await api.saveExportedVideo(new Uint8Array([4, 5, 6]).buffer, "movie.mp4");
	assert.equal(result.path, "/exports/movie.mp4");
	assert.deepEqual(calls.map(({ method }) => method), [
		"openExportStream", "closeExportStream", "finalizeExportedVideo",
	]);
	assert.deepEqual([...posts[0].options.body], [4, 5, 6]);
	assert.equal(calls[2].args[0].fileName, "movie.mp4");
});

test("a failed upload aborts its temporary stream", async () => {
	const { api, calls } = createBridge({
		handleNative: (method) => method === "openExportStream"
			? { success: true, streamId: "s2", tempPath: "/tmp/s2.mp4" }
			: { success: true, tempPath: null },
		fetch: async () => ({ status: 409, json: async () => ({ success: false, error: "disk full" }) }),
	});
	const result = await api.saveExportedVideo(new Uint8Array([7]).buffer, "movie.mp4");
	assert.equal(result.success, false);
	assert.match(result.error, /disk full/);
	assert.deepEqual(calls.map(({ method }) => method), ["openExportStream", "closeExportStream"]);
	assert.deepEqual(calls[1].args, ["s2", { abort: true }]);
});

test("a wallpaper File uploads through the byte channel instead of JSON", async () => {
	const bytes = new Uint8Array([9, 8, 7, 6]);
	const posts = [];
	const { api, calls } = createBridge({
		handleNative: (method) => {
			if (method === "openExportStream") {
				return { success: true, streamId: "wall-1", tempPath: "/tmp/wall-1.mp4" };
			}
			if (method === "finishWallpaperImport") {
				return { success: true, path: "/data/wallpapers/wallpaper-1.mp4" };
			}
			throw new Error(`unexpected method: ${method}`);
		},
		fetch: async (url, options) => {
			posts.push({ url, options });
			return { status: 200, json: async () => ({ success: true }) };
		},
	});
	const file = {
		name: "background.mp4",
		size: bytes.byteLength,
		slice(start, end) {
			const chunk = bytes.subarray(start, end);
			return {
				arrayBuffer: async () =>
					chunk.buffer.slice(chunk.byteOffset, chunk.byteOffset + chunk.byteLength),
			};
		},
	};
	const result = await api.importWallpaperVideo(file);
	assert.equal(result.success, true, JSON.stringify(result));
	assert.equal(result.path, "/data/wallpapers/wallpaper-1.mp4");
	assert.deepEqual(calls.map(({ method }) => method), [
		"openExportStream", "finishWallpaperImport",
	]);
	assert.deepEqual([...posts[0].options.body], [9, 8, 7, 6]);
	assert.equal(posts[0].url, "/__tapswoop/export?stream=wall-1&offset=0");
	assert.deepEqual(calls[1].args, ["wall-1", "background.mp4"]);
});

test("readLocalFile fetches native URL bytes into result.data", async () => {
	const bytes = new Uint8Array([10, 20, 30]);
	const { api } = createBridge({
		handleNative: () => ({ success: true, url: "http://127.0.0.1:41234/media/image.png" }),
		fetch: async () => ({ ok: true, arrayBuffer: async () => bytes.buffer }),
	});
	const result = await api.readLocalFile("/private/image.png");
	assert.equal(result.success, true);
	assert.ok(result.data instanceof Uint8Array);
	assert.deepEqual([...result.data], [10, 20, 30]);
});

test("request ids carry a per-document epoch so stale completions miss fresh calls", async () => {
	const oldBridge = createBridge({
		handleNative: () => ({ success: true, path: "/old" }),
	});
	await oldBridge.api.getCurrentVideoPath();
	const oldId = oldBridge.calls[0].id;

	const freshBridge = createBridge({
		handleNative: () => new Promise(() => {}),
	});
	const pendingCall = freshBridge.api.getCurrentVideoPath();
	const freshId = freshBridge.calls[0].id;
	assert.notEqual(freshId, oldId);
	let settled = false;
	pendingCall.then(() => { settled = true; }, () => { settled = true; });

	// NativeBridge echoes the old document's id into the new page after reload.
	freshBridge.window.__tapswoopNativeResolve(oldId, JSON.stringify({ success: true, path: "/stale" }));
	await Promise.resolve();
	await Promise.resolve();
	assert.equal(settled, false, "a stale id must not settle a new document's call");

	freshBridge.window.__tapswoopNativeResolve(freshId, JSON.stringify({ success: true, path: "/fresh" }));
	const freshResult = await pendingCall;
	assert.equal(freshResult.success, true);
	assert.equal(freshResult.path, "/fresh");
});

test("an injected bridge epoch namespaces request ids", async () => {
	const { api, calls } = createBridge({
		epoch: "doc-a",
		handleNative: () => ({ success: true, path: "/video.mp4" }),
	});
	await api.getCurrentVideoPath();
	await api.getCurrentVideoPath();
	assert.deepEqual(calls.map(({ id }) => id), ["doc-a:1", "doc-a:2"]);
});

test("native rejection does not report optimistic success for mutating methods", async () => {
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method + " exploded"); },
	});
	const cases = [
		["saveProjectFile", [{}, "take", "/projects/take.tapswoop"]],
		["createProjectFile", [{}]],
		["trashProjectFiles", [["/projects/a.tapswoop"]]],
		["deleteRecordingFile", ["/recordings/a.mp4"]],
		["finishRecordingImport", []],
		["setApplicationPreferences", [{ showInDock: false }]],
		["setRecordingPreferences", [{ microphoneEnabled: true }]],
	];
	for (const [method, args] of cases) {
		const result = await api[method](...args);
		assert.equal(result.success, false, method);
		assert.match(result.error, /^native call failed: /, method);
		assert.match(result.error, new RegExp(method + " exploded"), method);
	}
});

test("account deletion is a mutating native call and never reports optimistic success", async () => {
	const { api, calls } = createBridge({
		handleNative: (method) => {
			assert.equal(method, "authDeleteAccount");
			return { success: true, feedbackDeleted: 2, anonymous: false };
		},
	});
	const result = await api.authDeleteAccount();
	assert.deepEqual(JSON.parse(JSON.stringify(result)), {
		success: true,
		feedbackDeleted: 2,
		anonymous: false,
	});
	assert.equal(calls.length, 1);
	assert.equal(calls[0].method, "authDeleteAccount");

	const failing = createBridge({
		handleNative: (method) => {
			throw new Error(method + " exploded");
		},
	});
	const failed = await failing.api.authDeleteAccount();
	assert.equal(failed.success, false);
	assert.match(failed.error, /native call failed/);

	const dev = createBridge({});
	assert.deepEqual(JSON.parse(JSON.stringify(await dev.api.authDeleteAccount())), {
		success: false,
		error: "unconfigured",
	});
});

test("non-mutating native rejection keeps the neutral dev fallback", async () => {
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method + " exploded"); },
	});
	const directory = await api.getProjectsDirectory();
	assert.equal(directory.success, true);
	assert.equal(directory.path, "/projects");
	const duplicates = await api.findDuplicateRecordingSources();
	assert.equal(duplicates.success, true);
	assert.deepEqual([...duplicates.value], []);
});

test("a failed native sync write does not report optimistic success", () => {
	const { api } = createBridge({
		handleNative: () => ({ success: true }),
		getSync: (method) => {
			if (method === "setAppSetting") throw new Error("settings unavailable");
			return "null";
		},
	});
	const result = api.setAppSetting("k", "v");
	assert.equal(result, null);
	assert.ok(!result);
});

test("findDuplicateRecordingSources dev fallback uses the value key", async () => {
	const { api } = createBridge({});
	const result = await api.findDuplicateRecordingSources();
	assert.equal(result.success, true);
	assert.deepEqual([...result.value], []);
});

test("native calls time out instead of hanging forever", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const call = api.saveProjectFile([], "take", "/projects/take.tapswoop");
	assert.equal(timers.active.size, 1);
	const [timer] = [...timers.active.values()];
	assert.equal(timer.ms, 30000);
	timer.callback();
	const result = await call;
	assert.equal(result.success, false);
	assert.match(result.error, /native call timed out: saveProjectFile/);
	assert.equal(timers.active.size, 0);
});

test("user-interaction native calls use the long timeout", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const call = api.relinkProjectRecording("/projects/a.tapswoop", "/recordings/a.mp4");
	assert.equal(timers.active.size, 1);
	const [timer] = [...timers.active.values()];
	assert.equal(timer.ms, 10 * 60 * 1000);
	timer.callback();
	const result = await call;
	assert.equal(result.success, false);
	assert.match(result.error, /native call timed out: relinkProjectRecording/);
});

test("account deletion uses the long timeout for the Google re-auth picker", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const call = api.authDeleteAccount();
	assert.equal(timers.active.size, 1);
	const [timer] = [...timers.active.values()];
	assert.equal(timer.ms, 10 * 60 * 1000);
	timer.callback();
	const result = await call;
	assert.equal(result.success, false);
	assert.match(result.error, /native call timed out: authDeleteAccount/);
});

test("auto-caption generation and model downloads use the long timeout", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const gen = api.generateAutoCaptions({ videoPath: "/recordings/a.mp4" });
	const dl = api.downloadCaptionModel("whisper-small");
	const dlParakeet = api.downloadParakeetModel("parakeet-v3");
	assert.equal(timers.active.size, 3);
	const list = [...timers.active.values()];
	assert.equal(list[0].ms, 10 * 60 * 1000);
	assert.equal(list[1].ms, 10 * 60 * 1000);
	assert.equal(list[2].ms, 10 * 60 * 1000);
	list[0].callback();
	list[1].callback();
	list[2].callback();
	assert.match((await gen).error, /native call timed out: generateAutoCaptions/);
	assert.match((await dl).error, /native call timed out: downloadCaptionModel/);
	assert.match((await dlParakeet).error, /native call timed out: downloadParakeetModel/);
});

test("settled native calls clear their timeout", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: (method) => {
			if (method === "getCurrentVideoPath") return { success: true, path: "/video.mp4" };
			throw new Error(method + " exploded");
		},
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const video = await api.getCurrentVideoPath();
	assert.equal(video.success, true);
	assert.equal(video.path, "/video.mp4");
	assert.equal(timers.active.size, 0);
	assert.equal(timers.cleared.length, 1);
	await api.getProjectsDirectory();
	assert.equal(timers.active.size, 0);
});

test("event subscriptions retry after a failed native subscribe", () => {
	let attempts = 0;
	const { api } = createBridge({
		handleNative: () => ({ success: true }),
		subscribe: () => {
			attempts++;
			if (attempts === 1) throw new Error("not ready");
		},
	});
	const first = api.onEditorModeChanged(() => {});
	assert.equal(attempts, 1);
	const second = api.onEditorModeChanged(() => {});
	assert.equal(attempts, 2, "the failed channel must be retried");
	api.onEditorModeChanged(() => {});
	assert.equal(attempts, 2, "a successful subscription is cached");
	first();
	second();
});

test("a failed or empty bridge token read retries on the next request", async () => {
	let reads = 0;
	const posts = [];
	const { api } = createBridge({
		handleNative: () => ({ success: true }),
		getSync: (method) => {
			if (method !== "getBridgeToken") return "null";
			reads++;
			if (reads === 1) throw new Error("token not ready");
			if (reads === 2) return "null";
			return JSON.stringify("tok-9");
		},
		fetch: async (url) => {
			posts.push(url);
			return { status: 200, json: async () => ({ success: true }) };
		},
	});
	await api.writeExportStreamChunk("s", 0, new Uint8Array([1]));
	assert.equal(reads, 1);
	assert.ok(!posts[0].includes("token="));
	await api.writeExportStreamChunk("s", 1, new Uint8Array([1]));
	assert.equal(reads, 2);
	assert.ok(!posts[1].includes("token="));
	await api.writeExportStreamChunk("s", 2, new Uint8Array([1]));
	assert.equal(reads, 3);
	assert.ok(posts[2].endsWith("&token=tok-9"));
	await api.writeExportStreamChunk("s", 3, new Uint8Array([1]));
	assert.equal(reads, 3, "a valid token is cached");
	assert.ok(posts[3].endsWith("&token=tok-9"));
});

// ---------------------------------------------------------------------------
// Pre-Play fix pass: export timeouts, fail-closed fallbacks, token redaction
// ---------------------------------------------------------------------------

test("export finalize and native export finish use the long timeout", async () => {
	const timers = fakeTimers();
	const { api } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const finalize = api.finalizeExportedVideo({ tempPath: "/tmp/t.mp4", fileName: "movie.mp4" });
	const nativeFinish = api.nativeVideoExportFinish({ sessionId: "s1" });
	const staticLayout = api.nativeStaticLayoutExport({ sessionId: "s1" });
	const gif = api.optimizeGif("gif-1", new ArrayBuffer(4));
	assert.equal(timers.active.size, 4);
	for (const timer of timers.active.values()) {
		assert.equal(timer.ms, 10 * 60 * 1000);
	}
	for (const timer of timers.active.values()) timer.callback();
	assert.match((await finalize).error, /native call timed out: finalizeExportedVideo/);
	assert.match((await nativeFinish).error, /native call timed out: nativeVideoExportFinish/);
	assert.match((await staticLayout).error, /native call timed out: nativeStaticLayoutExport/);
	assert.match((await gif).error, /native call timed out: optimizeGif/);
});

test("path-only muxExportedVideoAudioFromPath crosses native with the long timeout", async () => {
	const timers = fakeTimers();
	const { api, calls } = createBridge({
		handleNative: () => new Promise(() => {}),
		globals: { setTimeout: timers.setTimeout, clearTimeout: timers.clearTimeout },
	});
	const call = api.muxExportedVideoAudioFromPath("/tmp/video.mp4", {
		audioMode: "copy-source",
		audioSourcePath: "/tmp/audio.m4a",
	});
	assert.equal(calls.length, 1);
	assert.equal(calls[0].method, "muxExportedVideoAudioFromPath");
	assert.equal(timers.active.size, 1);
	const [timer] = [...timers.active.values()];
	assert.equal(timer.ms, 10 * 60 * 1000);
	timer.callback();
	const result = await call;
	assert.equal(result.success, false);
	assert.match(result.error, /native call timed out: muxExportedVideoAudioFromPath/);
});

test("byte-carrying mux calls still never cross the JSON transport", async () => {
	const { api, calls } = createBridge({
		handleNative: () => ({ success: true }),
	});
	const fromPath = await api.muxExportedVideoAudioFromPath("/tmp/video.mp4", {
		audioMode: "edited-track",
		editedAudioData: new ArrayBuffer(8),
	});
	assert.equal(fromPath.success, false);
	assert.match(fromPath.error, /binary transport unavailable: muxExportedVideoAudioFromPath/);
	const fromBuffer = await api.muxExportedVideoAudio(new ArrayBuffer(8), { audioMode: "copy-source" });
	assert.equal(fromBuffer.success, false);
	assert.match(fromBuffer.error, /binary transport unavailable: muxExportedVideoAudio/);
	assert.deepEqual(calls, []);
});

test("permission statuses fail closed on a real native error instead of reporting granted", async () => {
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method + " exploded"); },
	});
	const screen = await api.getScreenRecordingPermissionStatus();
	assert.equal(screen.success, false);
	assert.equal(screen.status, "denied");
	assert.match(screen.error, /getScreenRecordingPermissionStatus exploded/);

	const media = await api.getMediaPermissionStatus();
	assert.equal(media.success, false);
	assert.equal(media.microphone, "denied");
	assert.equal(media.camera, "denied");

	const accessibility = await api.getAccessibilityPermissionStatus();
	assert.equal(accessibility.success, false);
	assert.equal(accessibility.trusted, false);
});

test("permission statuses never report granted even for an unimplemented native method", async () => {
	// Kotlin's unimplemented signal is an error whose message is the method
	// name; a fabricated `granted` is not a neutral fallback for these.
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method); },
	});
	const screen = await api.getScreenRecordingPermissionStatus();
	assert.equal(screen.success, false);
	assert.notEqual(screen.status, "granted");
});

test("settings and navigation side effects surface native failures instead of dev success", async () => {
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method + " exploded"); },
	});
	const cases = [
		["openAccessibilityPreferences", []],
		["openScreenRecordingPreferences", []],
		["openMediaPermissionPreferences", []],
		["showRecordingPermissions", []],
		["openProjectsDirectory", []],
		["openRecordingsFolder", []],
		["openLoadingRecordingEditor", []],
		["showProjectDashboard", []],
		["switchToEditor", []],
	];
	for (const [method, args] of cases) {
		const result = await api[method](...args);
		assert.equal(result.success, false, method);
		assert.match(result.error, /native call failed: /, method);
	}
});

test("boolean side effects return false (not a truthy object) on a real native error", async () => {
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method + " exploded"); },
	});
	assert.equal(await api.authStorageAvailable(), false);
	assert.equal(await api.showOnboardingWindow({ preview: false }), false);
	assert.equal(await api.closeOnboardingWindow(), false);
});

test("genuinely unimplemented native methods keep their documented dev fallback", async () => {
	// Kotlin signals unimplemented with message === method name.
	const { api } = createBridge({
		handleNative: (method) => { throw new Error(method); },
	});
	assert.equal(await api.authStorageAvailable(), true);
	assert.equal(await api.showOnboardingWindow({ preview: false }), true);
	const announcements = await api.getAnnouncements();
	assert.equal(announcements.success, true);
	assert.deepEqual([...announcements.announcements], []);
	const summary = await api.getUpdateStatusSummary();
	assert.equal(summary.status, "idle");
});

test("result-bytes fetch failures redact loopback tokens from logs", async () => {
	const secret = "s3cr3t-loopback-token";
	const { api, logs } = createBridge({
		token: secret,
		handleNative: () => ({
			success: true,
			url: `http://127.0.0.1:41234/media/image.png?x=1&token=${secret}&t=${secret}`,
		}),
		fetch: async () => { throw new Error("network down"); },
	});
	const result = await api.readLocalFile("/private/image.png");
	assert.equal(result.success, false);
	const logged = logs.map((args) => args.map(String).join(" ")).join("\n");
	assert.ok(!logged.includes(secret), "loopback token must not reach the log");
	assert.match(logged, /\[redacted\]/);
	assert.match(logged, /media\/image\.png/);
});

test("export chunk failures redact loopback tokens from the returned error", async () => {
	const secret = "s3cr3t-loopback-token";
	const { api } = createBridge({
		token: secret,
		handleNative: () => ({ success: true }),
		fetch: async (url) => { throw new Error("POST failed: " + url); },
	});
	const result = await api.writeExportStreamChunk("s", 0, new Uint8Array([1]));
	assert.equal(result.success, false);
	assert.ok(!result.error.includes(secret), "loopback token must not reach the caller-visible error");
	assert.match(result.error, /\[redacted\]/);
});
