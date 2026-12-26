/**
 * The committed Cut Room has custom UI absent from the upstream checkout.
 * Update the Android exporter without replacing that UI or renaming shared
 * Rollup symbols. Fail on drift. A full Android build wires the same imports
 * directly in modernExportPrepare.ts and vite.android.config.mjs.
 */
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { readFileSync, readdirSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { patchDemuxWorker } from "../tapswoop-upstream/androidDemuxRead.mjs";

const check = process.argv.includes("--check");
const upstream = new URL("../tapswoop-upstream/", import.meta.url);
const assets = new URL("../app/src/main/assets/renderer/assets/", import.meta.url);
const require = createRequire(upstream);
const { buildSync } = require("esbuild");
const read = path => readFileSync(path, "utf8");
function bundle(prefix) {
	const names = readdirSync(assets).filter(f => f.startsWith(prefix + "-") && f.endsWith(".js"));
	assert.equal(names.length, 1, "Recheck " + prefix + " chunk");
	return new URL(names[0], assets);
}
function replaceOnce(source, before, after) {
	if (source.includes(after)) return source;
	assert.equal(source.split(before).length, 2, "Recheck export hook " + before);
	return source.replace(before, () => after);
}

const editorPath = bundle("EditorWindow"), exporterPath = bundle("modernVideoExporter");
let editor = read(editorPath), exporter = read(exporterPath);
const pattern = /"KGZ1bmN0aW9u[A-Za-z0-9+/=]+"/g;
const original = read(new URL("node_modules/web-demuxer/dist/web-demuxer.js", upstream));
const worker = patchDemuxWorker(original).match(pattern)[0];
assert.equal(editor.match(pattern)?.length, 1);
const existing = editor.match(pattern)[0];
assert(existing === original.match(pattern)[0] || existing === worker, "Unexpected packaged demuxer");
editor = editor.replace(existing, worker);
editor = replaceOnce(editor, "update(e,t,n,a,r=!1,i,o){if(0===e.length||n.width<=0",
	"update(e,t,n,a,r=!1,i,o,echoTarget){if(0===e.length||n.width<=0");
editor = replaceOnce(editor, "FE(r,n.x+e.cx*n.width,n.y+e.cy*n.height,i*this.config.clickEffectScale",
	"FE(echoTarget??r,n.x+e.cx*n.width,n.y+e.cy*n.height,i*this.config.clickEffectScale");

for (const marker of ["this.scene.videoSprite=new C(", "const u=t(d.croppedDisplayWidth,d.croppedDisplayHeight",
	"e.browser.renderer=new ci(", "h=await e.browser.streamingDecoder.loadMetadata(", "const b=Math.ceil(w*e.config.frameRate)"]) {
	assert(exporter.includes(marker), "Recheck Rollup binding " + marker);
}
const oldEntry = 'import{trySurfaceExport}from"./androidSurfaceExport.js";const surfaceRadius=t;';
const entry = 'import{trySurfaceExport}from"./androidSurfaceExport.js";const surfaceRadius=t,surfaceKeyInterval=n;';
if (exporter.startsWith(oldEntry)) exporter = entry + exporter.slice(oldEntry.length);
else if (!exporter.startsWith(entry)) exporter = entry + exporter;
const declarationBefore = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform();let n=!1,r=!1;';
const oldDeclaration = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform(),deferAndroidEncoder=!i.nativeFailure&&!e.config.forceSoftwareEncoding&&!!globalThis.__tapswoopHost?.startSurfaceExport;let n=!1,r=!1;';
// The minified fallback block shadows the hooks parameter `t` with a local
// hasAudio boolean, so keep a separate alias for deferred encoder init.
const declaration = 'const a=i.nativeFailure||e.config.forceSoftwareEncoding?"webcodecs":e.config.backendPreference??"auto",o=t.getRuntimePlatform(),deferAndroidEncoder=!i.nativeFailure&&!e.config.forceSoftwareEncoding&&!!globalThis.__tapswoopHost?.startSurfaceExport;const surfaceExportHooks=t;let n=!1,r=!1;';
if (exporter.includes(declaration)) {
	// Already synced.
} else if (exporter.includes(oldDeclaration)) {
	exporter = replaceOnce(exporter, oldDeclaration, declaration);
} else exporter = replaceOnce(exporter, declarationBefore, declaration);
exporter = replaceOnce(
	exporter,
	'else try{const i=await t.initializeEncoder();',
	'else if(deferAndroidEncoder)e.flow.keyFrameInterval=surfaceKeyInterval(e.config.frameRate,e.config.encodingMode);else try{const i=await t.initializeEncoder();',
);
const at = 'const t="none"!==g.audioMode;if(e.browser.muxer=new Re(';
const patchedAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(e.browser.muxer=new Re(';
const oldDeferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await t.initializeEncoder();if(e.browser.muxer=new Re(';
const deferredAt = 'const t="none"!==g.audioMode;if(!f){const result=await trySurfaceExport(e,h,b,t,C,surfaceRadius,ci);if(result)return{kind:"complete",result}}if(deferAndroidEncoder)await surfaceExportHooks.initializeEncoder();if(e.browser.muxer=new Re(';
if (exporter.includes(deferredAt)) {
	// Already synced.
} else if (exporter.includes(oldDeferredAt)) {
	exporter = replaceOnce(exporter, oldDeferredAt, deferredAt);
} else if (exporter.includes(at)) exporter = replaceOnce(exporter, at, deferredAt);
else exporter = replaceOnce(exporter, patchedAt, deferredAt);

const compiled = buildSync({
	entryPoints: [fileURLToPath(new URL("src/lib/exporter/androidSurfaceExport.ts", upstream))],
	write: false, bundle: true, format: "esm", minify: true, target: "chrome130", metafile: true,
});
assert.equal(Object.keys(compiled.metafile.inputs).length, 1, "Unexpected runtime dependency");
for (const [path, code] of [[editorPath, editor], [exporterPath, exporter],
	[new URL("androidSurfaceExport.js", assets), compiled.outputFiles[0].text]]) {
	if (check) assert(read(path) === code, "Stale exporter " + path);
	else writeFileSync(path, code);
}
