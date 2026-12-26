/** Run the packaged exporter in an already open debug WebView, without
 * changing the active project or publishing anything to the gallery. */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { closeSync, openSync, writeFileSync } from "node:fs";
import { mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { appProcessId, execOut, forward, push, shell } from "./adb.mjs";

const serial = process.env.TAPSWOOP_DEVICE || "emulator-5554";
assert(process.argv.includes("--phone") || /^emulator-/.test(serial), "Pass --phone to test on a phone");
const pkg = "app.tapswoop.android.debug";
const duration = Number(process.env.BENCH_SECONDS || 6);
const rate = Number(process.env.BENCH_FPS || 30);
assert(Number.isInteger(duration) && duration >= 2 && duration <= 300);
assert([3, 12, 30, 60].includes(rate));
const mode = process.argv.includes("--fast") ? "fast" : "quality";
const cancel = process.argv.includes("--cancel");
const isolated = process.argv.includes("--isolated");
const silent = process.argv.includes("--silent");
// Control run using the stock WORKERFS transport and original encoder path.
const stock = process.argv.includes("--stock");
const fallback = stock || process.argv.includes("--webcodecs");
const worker = stock ? (await readFile(new URL(
	"../tapswoop-upstream/node_modules/web-demuxer/dist/web-demuxer.js", import.meta.url), "utf8"))
	.match(/"(KGZ1bmN0aW9u[A-Za-z0-9+/=]+)"/)[1] : null;
const tag = process.env.BENCH_TAG || "current";
assert(/^[\w-]+$/.test(tag));
const dir = fileURLToPath(new URL("./verification/export-benchmark/", import.meta.url));
await mkdir(dir, { recursive: true });
const name = `bench-${randomUUID()}.mp4`;
const temp = "/data/local/tmp/" + name;
const path = "files/media/recordings/" + name;
const src = dir + `pattern-${duration}-${rate}.mp4`;
const output = dir + `${tag}-${mode}-${duration}-${rate}`;
const moduleName = (await readdir(new URL("../app/src/main/assets/renderer/assets/", import.meta.url)))
	.find(file => /^modernVideoExporter-.*\.js$/.test(file));
assert(moduleName);
const pid = await appProcessId(pkg);
assert(pid, "Launch TapSwoop debug first");
execFileSync("ffmpeg", ["-v", "error", "-y", "-f", "lavfi", "-i",
	`testsrc2=size=870x1920:rate=${rate}:duration=${duration}`, "-itsoffset", "0.336333",
	"-f", "lavfi", "-i", `sine=frequency=440:sample_rate=48000:duration=${duration - .37}`,
	"-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p",
	...(silent ? ["-an"] : ["-c:a", "aac", "-b:a", "128k"]), src]);
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const { chromium } = createRequire(import.meta.url)("../tapswoop-upstream/node_modules/playwright");
const browser = await chromium.connectOverCDP("http://127.0.0.1:9222");
const page = browser.contexts().flatMap(c => c.pages()).find(p => p.url().includes("windowType=editor"));
let result;
try {
	assert(page);
	await push(src, temp);
	const copy = await shell(["run-as", pkg, "cp", temp, path]);
	assert.equal(copy.code, 0, copy.stderr);
	page.on("console", msg => {
		if (/\[VideoExporter\]|\[SurfaceExport\]/.test(msg.text())) console.log(msg.text().slice(0, 150));
	});
	result = await page.evaluate(async ({ name, moduleName, duration, mode, isolated, cancel, fallback, worker }) => {
		const { ModernVideoExporter } = await import("/assets/" + moduleName);
		const file = (await window.electronAPI.listRecordings()).value.find(f => f.name === name);
		if (!file?.url) throw Error("Missing benchmark source");
		const visits = Array.from({ length: Math.floor(duration / 2.5) }, (_, i) => 250 + 2500 * i);
		const width = 870, height = 1920, frameRate = 60;
		const bitrate = mode === "fast" ? Math.round(4e6 * Math.sqrt(2)) : width * height * frameRate * .3;
		let stoppedAt = 0;
		const exporter = new ModernVideoExporter({
			onProgress: event => {
				if (cancel && !stoppedAt && event.currentFrame >= 15 && event.currentFrame < event.totalFrames) {
					stoppedAt = event.currentFrame;
					exporter.cancel();
				}
			},
			width, height, bitrate, frameRate, encodingMode: mode, maxEncodeQueue: 24,
			videoUrl: file.url, codec: "avc1.640033", backendPreference: "webcodecs",
			wallpaper: "/wallpapers/midnight-gradient.jpg", showShadow: true, shadowIntensity: .4,
			padding: 35, borderRadius: 3, backgroundBlur: 0, showCursor: false,
			cropRegion: { x: 0, y: 0, width: 1, height: 1 },
			zoomClassicMode: true, zoomMotionBlur: .2, cursorClickEffect: "echo",
			cursorClickEffectScale: 1.2, cursorClickEffectOpacity: .9,
			cursorClickEffectDurationMs: 420, cursorClickEffectColor: "#2563EB",
			cursorTelemetry: visits.map((t, i) => ({ timeMs: t + 250, cx: i%2 ? .7 : .3,
				cy: i%2 ? .65 : .4, interactionType: "click", button: 1 })),
			zoomRegions: visits.map((t, i) => ({ id: "z" + i, startMs: t, endMs: t + 2000,
				fitTransitions: true, depth: 2, focus: { cx: i%2 ? .7 : .3, cy: i%2 ? .65 : .4 } })),
			clipRegions: [{ id: "clip", startMs: 0, endMs: duration * 1000, sourceStartMs: 0, speed: 1 }],
		});
		const host = window.__tapswoopHost;
		const WorkerClass = window.Worker;
		let stockUrl, replaced = 0;
		const display = document.body.style.display;
		const demos = [...document.querySelectorAll("video")].filter(v => !v.paused);
		try {
			// Isolate the exporter from the welcome page's two looping videos.
			if (isolated) {
				document.body.style.display = "none";
				for (const video of demos) video.pause();
			}
			if (fallback) window.__tapswoopHost = { ...host, startSurfaceExport: undefined };
			if (worker) {
				stockUrl = URL.createObjectURL(new Blob([atob(worker)], { type: "text/javascript" }));
				window.Worker = class extends WorkerClass {
					constructor(url, options) {
						if (options?.name === "web-demuxer") {
							url = stockUrl;
							replaced++;
						}
						super(url, options);
					}
				};
			}
			const start = performance.now();
			const { success, error, metrics, tempFilePath } = await exporter.export();
			return { success, error, metrics, tempFilePath, elapsedMs: performance.now() - start, bitrate, stoppedAt, replaced };
		} finally {
			if (worker) {
				window.Worker = WorkerClass;
				URL.revokeObjectURL(stockUrl);
			}
			if (fallback) window.__tapswoopHost = host;
			if (isolated) {
				document.body.style.display = display;
				for (const video of demos) void video.play().catch(() => {});
			}
		}
	}, { name, duration, moduleName, mode, isolated, cancel, fallback, worker });
	if (stock) assert(result.replaced > 0, "No stock demuxer was started");
	if (cancel) {
		assert(!result.success && !result.tempFilePath && result.stoppedAt > 0 && /cancel/i.test(result.error), JSON.stringify(result));
		console.log("Cancelled at frame", result.stoppedAt, "with no completed file");
	} else {
		assert(result.success && result.tempFilePath, result.error);
		if (fallback) assert.equal(result.metrics.encodeBackend, "webcodecs");
		const { diagnostics, ...metrics } = result.metrics;
		const summary = { elapsedMs: result.elapsedMs, bitrate: result.bitrate, isolated, stock, ...metrics };
		console.log(summary);
		await writeFile(output + ".json", JSON.stringify(summary, null, 2));
		const fd = openSync(output + ".mp4", "w");
		try {
			await execOut(["run-as", pkg, "cat", result.tempFilePath], chunk => writeFileSync(fd, chunk));
		} finally {
			closeSync(fd);
		}
	}
} finally {
	if (result?.tempFilePath) await page.evaluate(p => window.electronAPI.discardExportedTemp(p), result.tempFilePath);
	await browser.close();
	await shell(["run-as", pkg, "rm", "-f", path]);
	await shell(["rm", "-f", temp]);
}
function probe(file, selector, fields) {
	return JSON.parse(execFileSync("ffprobe", ["-v", "error", "-select_streams", selector,
		"-show_entries", fields, "-show_data_hash", "sha256", "-of", "json", file], { maxBuffer: 8 * 1024 * 1024 }));
}
if (cancel) process.exit(0);
const mp4 = output + ".mp4";
const { streams: [video], frames } = probe(mp4, "v:0", "stream=codec_name,width,height,profile,bit_rate:frame=pts_time");
assert.deepEqual([video.codec_name, video.width, video.height], ["h264", 870, 1920]);
assert.equal(frames.length, duration * 60);
for (const [i, f] of frames.entries()) assert(Math.abs(f.pts_time - i / 60) < .000011, "CFR at " + i);
const packets = file => probe(file, "a:0", "packet=data_hash,pts_time").packets;
const expected = packets(src), actual = packets(mp4);
assert((silent || actual.length) && expected.length === actual.length);
for (const [i, p] of actual.entries()) {
	assert.equal(p.data_hash, expected[i].data_hash);
	assert(Math.abs(p.pts_time - expected[i].pts_time) < .001);
}
console.log({ video, frames: frames.length, matchingAacPackets: actual.length });
