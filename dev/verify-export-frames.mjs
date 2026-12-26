/** Exercise the packaged Android exporter in Chrome, with no phone or native writes.
 * --pressure models presentation of a non-preserved WebGL buffer while the encoder is full.
 */
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const { chromium } = createRequire(import.meta.url)("../tapswoop-upstream/node_modules/playwright");
const root = fileURLToPath(new URL("..", import.meta.url));
const renderer = process.env.EXPORT_TEST_ROOT || join(root, "app/src/main/assets/renderer");
const out = join(root, "dev/verification/export-frames");
await mkdir(out, { recursive: true });
const moduleName = (await readdir(join(renderer, "assets"))).find(name => /^modernVideoExporter-.*\.js$/.test(name));
assert(moduleName);
const pressure = process.argv.includes("--pressure");
const noCache = process.argv.includes("--no-cache");
const fullHd = process.argv.includes("--full-hd");
const surfaceFallback = process.argv.includes("--surface-fallback");
const soak = process.argv.includes("--soak");
const duration = soak ? 300 : process.argv.includes("--long") ? 20 : 4;
const sourceRate = soak ? 3 : 12;
const [width, height] = fullHd ? [864, 1920] : [576, 1280];
const cases = soak ? [["fast", 60]] : process.argv.includes("--matrix")
	? ["fast", "balanced", "quality"].flatMap(mode => [24, 30, 60].map(rate => [mode, rate]))
	: [["fast", 60], ["balanced", 30], ["quality", 24]];
const port = Number(process.env.EXPORT_TEST_PORT || 4493);
const fixture = join(out, `pattern-${duration}.mp4`);
execFileSync("ffmpeg", ["-loglevel", "error", "-y", "-f", "lavfi", "-i",
	`testsrc2=size=360x800:rate=${sourceRate}:duration=${duration}`, "-c:v", "libx264", "-pix_fmt", "yuv420p", fixture]);
const source = (await readFile(fixture)).toString("base64");
const server = spawn(process.execPath, ["dev/serve.mjs", "--root", renderer, "--port", String(port)], { cwd: root });
let browser;
try {
	for await (const chunk of server.stdout) if (chunk.toString().includes("listening")) break;
	assert(server.exitCode === null, "Could not start renderer server");
	browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHROMIUM_CHANNEL || "chrome" });
	const page = await browser.newPage({ viewport: { width: 390, height: 800 }, hasTouch: true, isMobile: true });
	page.on("pageerror", e => console.error(e.message));
	await page.addInitScript(() => { window.__tapswoopHost = {}; });
	await page.goto(`http://127.0.0.1:${port}/?windowType=editor`);
	for (const [encodingMode, frameRate] of cases) {
		const bitrate = Math.round(Math.max(
			(fullHd ? 8e6 : 5e6) * Math.sqrt(Math.max(1, frameRate / 30)) * { fast: 0.5, balanced: 0.8, quality: 1 }[encodingMode],
			encodingMode === "quality" ? width * height * frameRate * 0.3 : 0,
		));
		const result = await page.evaluate(async ({ moduleName, source, pressure, encodingMode, frameRate, width, height, bitrate, noCache, soak, surfaceFallback }) => {
			const { ModernVideoExporter } = await import(`/assets/${moduleName}`);
			const url = URL.createObjectURL(new Blob([Uint8Array.from(atob(source), c => c.charCodeAt(0))], { type: "video/mp4" }));
			const api = window.electronAPI;
			const original = { openExportStream: api.openExportStream, writeExportStreamChunk: api.writeExportStreamChunk,
				closeExportStream: api.closeExportStream, discardExportedTemp: api.discardExportedTemp };
			let bytes = new Uint8Array();
			let size = 0;
			const sink = { success: true, streamId: "test", tempPath: "fixture.mp4" };
			api.openExportStream = async () => sink;
			api.writeExportStreamChunk = async (_, position, chunk) => {
				if (position + chunk.byteLength > bytes.length) {
					const next = new Uint8Array(Math.max(2 * bytes.length, position + chunk.byteLength));
					next.set(bytes);
					bytes = next;
				}
				bytes.set(chunk, position);
				size = Math.max(size, position + chunk.byteLength);
				return { success: true };
			};
			api.closeExportStream = async () => ({ ...sink, bytesWritten: size });
			let plan;
			if (surfaceFallback) {
				// Inspect the same binary plan the phone would receive, then force a
				// device error. The fallback must start at the first camera pose.
				window.__tapswoopHost.startSurfaceExport = () => {
					const length = new DataView(bytes.buffer).getUint32(0, true);
					plan = JSON.parse(new TextDecoder().decode(bytes.subarray(4, 4 + length)));
					const poses = new Float32Array(bytes.buffer.slice(4 + length, 4 + length + plan.frameCount * 36));
					plan.peak = Math.max(...poses.filter((_, i) => i % 9 === 0));
					plan.first = poses[0];
					plan.last = poses.at(-9);
					size = 0;
					return "test";
				};
				window.__tapswoopHost.surfaceExportStatus = () => '{"done":true,"error":"forced fallback"}';
				api.discardExportedTemp = async () => ({ success: true });
			}
			try {
				const visits = Array.from({ length: soak ? 15 : 1 }, (_, i) => i * 20_000);
				const exporter = new ModernVideoExporter({
					width, height, frameRate, encodingMode, maxEncodeQueue: 24, bitrate,
					videoUrl: url, codec: "avc1.640033", backendPreference: "webcodecs",
					wallpaper: "#406080", showShadow: true, shadowIntensity: 0.4,
					padding: 6, borderRadius: 12, backgroundBlur: 0, showCursor: false,
					cropRegion: { x: 0, y: 0, width: 1, height: 1 },
					zoomClassicMode: true, zoomMotionBlur: 0.2, cursorClickEffect: "echo",
					cursorClickEffectDurationMs: 420, cursorClickEffectColor: "#2563EB",
					cursorTelemetry: visits.map(t => ({ timeMs: t + 3200, cx: 0.5, cy: 0.5, interactionType: "click", button: 1 })),
					zoomRegions: visits.map(t => ({ id: `zoom-${t}`, startMs: t + 1000, endMs: t + 2500,
						fitTransitions: true, depth: 2, focus: { cx: 0.35, cy: 0.4 } })),
				});
				const { flow, browser, metrics } = exporter.session;
				let presentations = 0, reused = 0;
				const encode = exporter.operations.encodeRenderedFrame;
				exporter.operations.encodeRenderedFrame = (...args) => {
					if (noCache) browser.cacheComposite = false;
					if (browser.reuseComposite) reused++;
					return encode(...args);
				};
				if (pressure) {
					const backlog = flow.getCurrentEncodeBacklog.bind(flow);
					const wait = flow.waitForEncodeCapacity.bind(flow);
					// Force one wait every 17 frames, independently of hardware timing.
					const blocked = () => metrics.processedFrameCount === 7 + 17 * presentations;
					flow.getCurrentEncodeBacklog = () => blocked() ? 1000 : backlog();
					flow.waitForEncodeCapacity = async () => {
						if (!blocked()) return wait();
						presentations++;
						const canvas = browser.renderer.getCanvas();
						const gl = canvas.getContext("webgl2") || canvas.getContext("webgl");
						if (!gl.getContextAttributes().preserveDrawingBuffer) {
							const clear = gl.getParameter(gl.COLOR_CLEAR_VALUE);
							gl.clearColor(0, 0, 0, 0);
							gl.clear(gl.COLOR_BUFFER_BIT);
							gl.clearColor(...clear);
						}
					};
				}
				const result = await exporter.export();
				if (surfaceFallback && (!plan?.circles || plan.frameCount !== result.metrics?.frameCount ||
					plan.peak < 1.45 || plan.first !== 1 || plan.last !== 1)) {
					throw Error("Invalid Android export plan " + JSON.stringify(plan));
				}
				if (!result.success || !size) throw Error(result.error || "No output");
				if (browser.renderer || browser.encoder || browser.heldComposite || browser.streamingDecoder || browser.muxer) {
					throw Error("Export resources still live");
				}
				const data = await new Promise((resolve, reject) => {
					const reader = new FileReader();
					reader.onload = () => resolve(reader.result.split(",")[1]);
					reader.onerror = () => reject(reader.error);
					reader.readAsDataURL(new Blob([bytes.subarray(0, size)]));
				});
				const { totalElapsedMs, rendererInitMs, decodeLoopMs, encodeWaitMs, renderFrameMs, peakEncodeQueueSize, encoderName } = result.metrics;
				return { data, presentations, reused, totalElapsedMs, rendererInitMs, decodeLoopMs, encodeWaitMs, renderFrameMs, peakEncodeQueueSize, encoderName };
			} finally {
				Object.assign(api, original);
				URL.revokeObjectURL(url);
			}
		}, { moduleName, source, pressure, encodingMode, frameRate, width, height, bitrate, noCache, soak, surfaceFallback });
		const { data, ...stats } = result;
		const output = join(out, `${encodingMode}-${frameRate}${soak ? "-soak" : duration > 4 ? "-long" : ""}${fullHd ? "-fhd" : ""}${pressure ? "-pressure" : ""}${noCache ? "-uncached" : ""}.mp4`);
		await writeFile(output, Buffer.from(data, "base64"));
		const { streams: [video], frames } = JSON.parse(execFileSync("ffprobe", ["-v", "error", "-select_streams", "v:0",
			"-show_entries", "stream=codec_name,width,height:frame=pts_time", "-of", "json", output], { maxBuffer: 4 * 1024 * 1024 }));
		assert.deepEqual([video.codec_name, video.width, video.height], ["h264", width, height]);
		assert.equal(frames.length, duration * frameRate);
		for (const [i, frame] of frames.entries()) assert(Math.abs(frame.pts_time - i / frameRate) < 0.00001, `PTS ${i}`);
		const pixels = execFileSync("ffmpeg", ["-v", "error", "-xerror", "-i", output, "-vf", "scale=36:80",
			"-pix_fmt", "gray", "-f", "rawvideo", "-"], { maxBuffer: frames.length * 36 * 80 + 1 });
		const stride = 36 * 80;
		assert.equal(pixels.length, frames.length * stride);
		const black = [];
		let changed = 0;
		for (let offset = 0; offset < pixels.length; offset += stride) {
			let luma = 0, delta = 0;
			for (let i = offset; i < offset + stride; i++) {
				luma += pixels[i];
				if (offset) delta += Math.abs(pixels[i] - pixels[i - stride]);
			}
			// The pattern is bright even at 1.5x. Detect a lost screen layer
			// behind the blue background or tap ring, not just solid black.
			if (luma / stride < 85) black.push(offset / stride);
			if (delta / stride > 0.5) changed++;
		}
		console.log({ encodingMode, frameRate, frames: frames.length, ...stats, changed, black });
		if (pressure) assert.equal(stats.presentations, Math.ceil((frames.length - 7) / 17));
		assert.deepEqual(black, [], "Unexpected black frames in bright pattern");
		assert(changed > duration * sourceRate, "Lost source or intermediate zoom frames");
	}
} finally {
	await browser?.close();
	if (server.exitCode === null) {
		server.kill();
		await once(server, "exit");
	}
}
