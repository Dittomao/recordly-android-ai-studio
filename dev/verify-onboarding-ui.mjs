/** Verify the TapSwoop tour, with and without discovery, in the packaged Android renderer. */
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdir, readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { join } from "node:path";

const root = fileURLToPath(new URL("..", import.meta.url));
const out = join(root, "dev", "verification", "onboarding");
const { chromium } = createRequire(import.meta.url)("../recordly-upstream/node_modules/playwright");
const port = Number(process.env.ONBOARDING_TEST_PORT || 4488);
const origin = `http://127.0.0.1:${port}`;
const seenKey = "recordly.tapswoop.onboarding.v1.seen";
const screenConfirmedKey = "recordly.tapswoop.onboarding.v1.screenConfirmed";
const acquisitionSubmittedKey = "recordly.tapswoop.onboarding.v1.acquisitionSubmitted";
// The packaged discovery grid distinguishes individual channels. The source
// checkout's older five-option list isn't the UI users see in the APK.
const acquisitionSources = ["play_store", "google_search", "reddit", "instagram", "whatsapp", "youtube", "x", "friends", "other"];
const acquisitionLabels = ["Google Play", "Google Search", "Reddit", "Instagram", "WhatsApp", "YouTube", "X", "Friend or family", "Other"];
const compareBeforeVideo = "/onboarding/compare-before.mp4";
const compareAfterVideo = "/onboarding/compare-after.mp4";
const compareBeforePoster = "/onboarding/compare-before.webp";
const compareAfterPoster = "/onboarding/compare-after.webp";
const server = spawn(process.execPath, ["dev/serve.mjs", "--port", String(port), "--root", "app/src/main/assets/renderer"], { cwd: root });
const testHost = `
const api = window.electronAPI;
const now = Date.now();
window.__tourTest = { hud: 0, openedSettings: 0, trusted: false, microphone: false, events: [] };
window.__recordlyHost = {};
api.getCurrentVideoPath = async () => ({ success: true, path: null });
api.listProjectFiles = async () => ({ success: true, entries: [{
  name: "Metro walkthrough", path: "/projects/Metro.recordly", createdAt: now, updatedAt: now,
  thumbnailPath: location.origin + "/fixtures/recording-thumbnail.jpg",
  isCurrent: false, isInProjectsDirectory: true,
}] });
api.listRecordings = async () => ({ success: true, value: [{
  name: "Clock tutorial.mp4", path: "/recordings/Clock tutorial.mp4", url: location.origin + "/fixtures/filmstrip.mp4",
  bytes: 47000, createdAt: now,
}] });
api.getAccessibilityPermissionStatus = async () => ({ success: true, trusted: window.__tourTest.trusted, prompted: false });
api.requestAccessibilityPermission = async () => {
  window.__tourTest.openedSettings++;
  window.__tourTest.trusted = true;
  return { success: true, trusted: true, prompted: true };
};
api.getMediaPermissionStatus = async () => ({
  success: true, microphone: window.__tourTest.microphone ? "granted" : "denied", camera: "denied",
});
api.requestMediaPermission = async (device) => {
  if (device !== "microphone") return { success: true, granted: false };
  window.__tourTest.microphone = true;
  return { success: true, granted: true };
};
api.showRecordingHud = async () => { window.__tourTest.hud++; return { success: true }; };
api.logAnalyticsEvent = async (event, params) => {
  window.__tourTest.events.push([event, params]);
  return { success: true };
};
`;

async function openPage(browser, {
	width = 390, height = 790, reducedMotion = "no-preference", theme, largeText = false, label = "page",
} = {}) {
	const page = await browser.newPage({ viewport: { width, height }, hasTouch: true, isMobile: true, reducedMotion });
	page.setDefaultTimeout(12_000);
	const errors = [];
	const external = new Set();
	page.on("pageerror", (error) => errors.push(error.message));
	await page.addInitScript(({ themeName }) => {
		if (!sessionStorage.getItem("onboarding-cleared")) {
			for (const storageKey of Object.keys(localStorage)) {
				if (storageKey.includes("onboarding")) localStorage.removeItem(storageKey);
			}
			sessionStorage.setItem("onboarding-cleared", "1");
		}
		if (themeName) localStorage.setItem("setting:recordly.theme", themeName);
	}, { themeName: theme });
	await page.route(new RegExp(`^https?://(?!127\\.0\\.0\\.1:${port}(?:/|$))`), (route) => {
		external.add(route.request().url());
		return route.abort();
	});
	const [shim, android] = await Promise.all([
		readFile(join(root, "bridge", "bridge.js"), "utf8"),
		readFile(join(root, "bridge", "android.js"), "utf8"),
	]);
	await page.route("**/__bridge/bridge.js", (route) => route.fulfill({
		contentType: "application/javascript",
		body: `${shim}\n(() => {${testHost}})();\n${android}`,
	}));
	await page.goto(`${origin}/?windowType=editor&onboardingPreview=0`);
	if (largeText) {
		await page.addStyleTag({ content: "html { -webkit-text-size-adjust: 200% !important; text-size-adjust: 200% !important; }" });
	}
	return { page, errors, external, label };
}
async function withPage(browser, options, callback) {
	const context = await openPage(browser, options);
	try {
		await callback(context.page);
		assert.deepEqual([...context.external], [], `${context.label}: attempted external network: ${[...context.external].join(", ")}`);
		assert.deepEqual(context.errors, [], `${context.label}: page errors: ${context.errors.join("; ")}`);
	} finally {
		await context.page.close();
	}
}
async function waitPage(page, expected, total = 6) {
	await page.waitForFunction(({ index, total }) => {
		const root = document.querySelector("[data-tapswoop-onboarding]");
		return root?.getAttribute("data-page") === String(index) &&
			document.querySelector(".cut-onboarding-count")?.textContent === `${index + 1} / ${total}`;
	}, { index: expected, total }, { timeout: 12_000 });
}
async function assertPage(page, tour, expected, total = 6) {
	await waitPage(page, expected, total);
	assert.equal(await tour.getAttribute("data-page"), String(expected), `expected onboarding page ${expected}`);
	assert.equal(await tour.locator(".cut-onboarding-count").textContent(), `${expected + 1} / ${total}`);
	const progress = tour.locator(".cut-onboarding-progress");
	assert.equal(await progress.getAttribute("aria-valuemax"), String(total));
	assert.equal(await progress.getAttribute("aria-valuenow"), String(expected + 1));
	const fillTransform = await progress.locator("span").evaluate((node) => node.style.transform);
	const scale = Number(/scaleX\(([^)]+)\)/.exec(fillTransform)?.[1]);
	assert.ok(Math.abs(scale - (expected + 1) / total) < 1e-6,
		`progress fill scaleX ${scale} does not match ${expected + 1}/${total}`);
}
async function assertNoOverflow(page, tour, label) {
	const metrics = await page.evaluate(() => {
		const root = document.querySelector("[data-tapswoop-onboarding]");
		const scroll = root?.querySelector(".cut-onboarding-scroll");
		return [window.innerWidth, document.documentElement.scrollWidth,
			root?.scrollWidth ?? 0, root?.clientWidth ?? 0, scroll?.scrollWidth ?? 0, scroll?.clientWidth ?? 0];
	});
	const [viewport, documentWidth, rootWidth, rootClient, scrollWidth, scrollClient] = metrics;
	assert.ok(documentWidth <= viewport + 1, `${label}: document overflows horizontally (${documentWidth} > ${viewport})`);
	assert.ok(rootWidth <= rootClient + 1, `${label}: onboarding overflows horizontally (${rootWidth} > ${rootClient})`);
	assert.ok(scrollWidth <= scrollClient + 1, `${label}: scroll area overflows horizontally (${scrollWidth} > ${scrollClient})`);
}
async function assertActionInViewport(page, locator, label, minHeight = 44) {
	await locator.waitFor({ state: "visible" });
	const rect = await locator.boundingBox();
	const viewport = page.viewportSize();
	assert.ok(rect && rect.x >= -1 && rect.y >= -1 &&
		rect.x + rect.width <= viewport.width + 1 && rect.y + rect.height <= viewport.height + 1,
		`${label} is outside the viewport: ${JSON.stringify(rect)}`);
	assert.ok(rect.height >= minHeight - 0.5, `${label} touch target is ${rect.height}px tall`);
}
async function assertImagesLoaded(locator, label) {
	const loaded = await locator.evaluate(async (image) => {
		if (!image.complete) {
			await new Promise((resolve) => {
				image.addEventListener("load", resolve, { once: true });
				image.addEventListener("error", resolve, { once: true });
			});
		}
		return image.naturalWidth > 0;
	});
	assert.ok(loaded, `${label}: image did not load`);
}
async function waitBothPlaying(page, label) {
	await page.waitForFunction(() => {
		const nodes = [...document.querySelectorAll("[data-tapswoop-onboarding] video")];
		return nodes.length === 2 && nodes.every((video) => !video.paused && video.readyState >= 2);
	}, null, { timeout: 10_000 }).catch(() => assert.fail(`${label}: compare videos did not both play`));
}
async function waitBothPaused(page, label) {
	await page.waitForFunction(() => {
		const nodes = [...document.querySelectorAll("[data-tapswoop-onboarding] video")];
		return nodes.length === 2 && nodes.every((video) => video.paused);
	}, null, { timeout: 10_000 }).catch(() => assert.fail(`${label}: compare videos did not both pause`));
}
async function videoTimes(page) {
	return page.evaluate(() =>
		[...document.querySelectorAll("[data-tapswoop-onboarding] video")].map((video) => video.currentTime),
	);
}
async function assertCompareMedia(page, tour, label, { initialValue = false } = {}) {
	const slider = tour.getByRole("slider", { name: "Image compare" });
	await slider.waitFor({ state: "visible" });
	assert.equal(await slider.count(), 1, `${label}: expected one Image compare slider`);
	assert.equal(await slider.getAttribute("aria-valuemin"), "0");
	assert.equal(await slider.getAttribute("aria-valuemax"), "100");
	if (initialValue) {
		assert.equal(await slider.getAttribute("aria-valuenow"), "50", `${label}: compare slider starts centered`);
	}
	const tags = await tour.locator(".cmp-tag").allTextContents();
	assert.deepEqual(tags.map((tag) => tag.trim()), ["Before", "After"], `${label}: compare tags`);
	const videos = tour.locator("video");
	assert.equal(await videos.count(), 2, `${label}: expected both compare videos`);
	await page.waitForFunction(() => {
		const nodes = [...document.querySelectorAll("[data-tapswoop-onboarding] video")];
		return nodes.length === 2 && nodes.every((node) => node.readyState >= 2 || node.error);
	}, null, { timeout: 10_000 });
	const info = await videos.evaluateAll((nodes) => nodes.map((node) => ({
		src: node.getAttribute("src"), currentSrc: node.currentSrc, poster: node.getAttribute("poster"),
		className: node.className, muted: node.muted, loop: node.loop, playsInline: node.playsInline,
		controls: node.controls, preload: node.preload, tabIndex: node.tabIndex,
		ariaHidden: node.getAttribute("aria-hidden"), disablePiP: node.disablePictureInPicture,
		width: node.videoWidth, height: node.videoHeight, duration: node.duration,
		error: node.error ? `${node.error.code}: ${node.error.message}` : null,
	})));
	const expected = [
		{ src: compareBeforeVideo, poster: compareBeforePoster },
		{ src: compareAfterVideo, poster: compareAfterPoster },
	];
	for (const expectation of expected) {
		const found = info.find((entry) => entry.src === expectation.src);
		assert.ok(found, `${label}: missing video ${expectation.src}`);
		const current = new URL(found.currentSrc);
		assert.deepEqual({ origin: current.origin, path: current.pathname }, { origin, path: expectation.src });
		assert.equal(found.poster, expectation.poster, `${label}: poster for ${expectation.src}`);
		assert.ok(found.className.split(/\s+/).includes("cut-onboarding-video"), `${label}: missing cut-onboarding-video class on ${expectation.src}`);
		assert.match(found.className, /cut-onboarding-compare-video/, `${label}: compare video style class on ${expectation.src}`);
		assert.deepEqual({
			muted: found.muted, loop: found.loop, playsInline: found.playsInline, controls: found.controls,
			preload: found.preload, tabIndex: found.tabIndex, ariaHidden: found.ariaHidden,
			disablePiP: found.disablePiP, error: found.error,
		}, {
			muted: true, loop: true, playsInline: true, controls: false,
			preload: "auto", tabIndex: -1, ariaHidden: "true", disablePiP: true, error: null,
		}, `${label}: invalid video attributes on ${expectation.src}`);
		assert.ok(found.width > 0 && found.height > 0, `${label}: missing video dimensions on ${expectation.src}`);
		assert.ok(Math.abs(found.width / found.height - 720 / 800) < 0.02, `${label}: video ratio ${found.width}x${found.height} on ${expectation.src}`);
		assert.ok(Number.isFinite(found.duration) && found.duration > 2, `${label}: video duration ${found.duration} on ${expectation.src}`);
		const videoResponse = await page.request.get(`${origin}${expectation.src}`);
		assert.equal(videoResponse.status(), 200, `${label}: video file did not load locally`);
		assert.match(videoResponse.headers()["content-type"] || "", /^video\//, `${label}: video content type`);
		const posterResponse = await page.request.get(`${origin}${expectation.poster}`);
		assert.equal(posterResponse.status(), 200, `${label}: poster did not load locally`);
		assert.match(posterResponse.headers()["content-type"] || "", /^image\//, `${label}: poster content type`);
	}
	const playback = tour.getByRole("button", { name: /^(Play|Pause) demo$/ });
	assert.equal(await playback.count(), 1, `${label}: expected one Play/Pause compare control`);
	assert.notEqual(await playback.getAttribute("data-demo-toggle"), null, `${label}: missing data-demo-toggle`);
	const toggleInfo = await playback.evaluate((node) => {
		const rect = node.getBoundingClientRect();
		return { width: rect.width, height: rect.height, insideCompare: Boolean(node.closest(".cmp")) };
	});
	assert.ok(toggleInfo.width >= 48 - 0.5 && toggleInfo.height >= 48 - 0.5,
		`${label}: playback toggle must be a 48px target (${toggleInfo.width}x${toggleInfo.height})`);
	assert.equal(toggleInfo.insideCompare, false, `${label}: playback toggle must sit outside the compare frame`);
	assert.equal(await tour.locator(".cut-onboarding-after-stage").count(), 0,
		`${label}: After must have no CSS cushion/backdrop layer - the wallpaper is baked into the video`);
	const fillInfo = await slider.evaluate((node) => {
		const box = node.getBoundingClientRect();
		const rects = [...node.querySelectorAll("video")].map((video) => {
			const rect = video.getBoundingClientRect();
			return { width: rect.width, height: rect.height };
		});
		return { box: { width: box.width, height: box.height }, rects };
	});
	for (const rect of fillInfo.rects) {
		assert.ok(Math.abs(rect.width - fillInfo.box.width) < 1.5 && Math.abs(rect.height - fillInfo.box.height) < 1.5,
			`${label}: each compare video must cover the whole stage (${rect.width}x${rect.height} vs ${fillInfo.box.width}x${fillInfo.box.height})`);
	}
	const caption = await tour.locator(".cut-onboarding-media-caption").innerText();
	assert.match(caption, /Drag to compare/, `${label}: caption row must carry the drag hint`);
	assert.match(caption, /Auto-zoom & backdrop/, `${label}: caption row must carry the backdrop note`);
	return { slider, playback };
}
async function assertWelcomeFit(page, tour, label) {
	const metrics = await page.evaluate(() => {
		const root = document.querySelector("[data-tapswoop-onboarding]");
		const compare = root?.querySelector(".cut-onboarding-compare .cmp");
		const knob = compare?.querySelector(".cmp-knob");
		const footer = root?.querySelector(".cut-onboarding-footer");
		const scroll = root?.querySelector(".cut-onboarding-scroll");
		if (!compare || !knob || !footer || !scroll) return null;
		const c = compare.getBoundingClientRect();
		const k = knob.getBoundingClientRect();
		const f = footer.getBoundingClientRect();
		const knobStyle = getComputedStyle(knob);
		return {
			compare: { top: c.top, bottom: c.bottom, left: c.left, right: c.right, width: c.width, height: c.height },
			knob: { top: k.top, bottom: k.bottom, left: k.left, right: k.right, width: k.width, height: k.height },
			footerTop: f.top,
			viewport: { width: window.innerWidth, height: window.innerHeight },
			scrollTop: scroll.scrollTop,
			scrollHeight: scroll.scrollHeight,
			clientHeight: scroll.clientHeight,
			knobAnimationName: knobStyle.animationName,
		};
	});
	assert.ok(metrics, `${label}: welcome compare, knob, scroll or footer missing`);
	const { compare, knob, viewport } = metrics;
	assert.ok(
		compare.top >= -0.5 && compare.left >= -0.5 &&
			compare.right <= viewport.width + 0.5 && compare.bottom <= viewport.height + 0.5,
		`${label}: welcome compare is outside the viewport: ${JSON.stringify(compare)}`,
	);
	assert.ok(
		compare.bottom <= metrics.footerTop + 0.5,
		`${label}: welcome compare bottom ${compare.bottom} overlaps the footer top ${metrics.footerTop}`,
	);
	assert.equal(metrics.scrollTop, 0, `${label}: welcome page must not be scrolled`);
	assert.ok(
		metrics.scrollHeight <= metrics.clientHeight + 1,
		`${label}: welcome page must fit without vertical scroll (${metrics.scrollHeight} > ${metrics.clientHeight})`,
	);
	assert.ok(
		knob.width >= 40 - 0.5 && knob.height >= 28 - 0.5,
		`${label}: compare handle pill is ${knob.width}x${knob.height}, expected at least 40x28px`,
	);
	assert.ok(
		knob.left >= compare.left - 0.5 && knob.right <= compare.right + 0.5 &&
			knob.top >= compare.top - 0.5 && knob.bottom <= compare.bottom + 0.5,
		`${label}: compare knob ${JSON.stringify(knob)} must sit inside the compare box ${JSON.stringify(compare)}`,
	);
	assert.notEqual(metrics.knobAnimationName, "none", `${label}: compare knob nudge hint must animate normally`);
	assert.ok(
		compare.width >= viewport.width * 0.7,
		`${label}: welcome compare must fill the frame width (${compare.width} of ${viewport.width}), not sit as a small island`,
	);
	return metrics;
}
async function assertBackDestination(destination, label, { comparePoster = false } = {}) {
	await destination.waitFor({ state: "visible" });
	assert.equal(await destination.evaluate((node) => node.inert), true, `${label}: destination must be inert`);
	assert.equal(await destination.getAttribute("aria-hidden"), "true", `${label}: destination must be aria-hidden`);
	assert.equal(await destination.locator("video").count(), 0, `${label}: destination must not contain video`);
	assert.equal(await destination.locator("button, input, a, [data-demo-toggle], [role='slider']").count(), 0,
		`${label}: destination must not contain controls`);
	if (!comparePoster) return;
	const before = destination.locator(`img[src$="${compareBeforePoster}"]`);
	const after = destination.locator(`img[src$="${compareAfterPoster}"]`);
	assert.equal(await before.count(), 1, `${label}: before compare poster missing`);
	assert.equal(await after.count(), 1, `${label}: after compare poster missing`);
	await assertImagesLoaded(before, `${label} before poster`);
	await assertImagesLoaded(after, `${label} after poster`);
	const tags = await destination.locator(".cmp-tag").allTextContents();
	assert.deepEqual(tags.map((tag) => tag.trim()), ["Before", "After"], `${label}: compare poster tags`);
	assert.equal(await destination.locator(".cut-demo").count(), 0, `${label}: welcome destination has no scene demo`);
}
async function assertAcquireSlide(page, tour, label) {
	assert.equal(await tour.getByRole("heading", { level: 1 }).innerText(),
		"Where did you hear about TapSwoop?", `${label}: acquire title`);
	await tour.getByText("Choose one, or skip.", { exact: true }).waitFor();
	assert.equal(await tour.locator(".cut-onboarding-stage").count(), 0,
		`${label}: acquire uses cards instead of a scene stage`);
	const group = tour.getByRole("radiogroup", { name: "Where did you hear about TapSwoop?", exact: true });
	await group.waitFor({ state: "visible" });
	const radios = group.getByRole("radio");
	assert.equal(await radios.count(), acquisitionSources.length, `${label}: native radio inputs`);
	const cards = group.locator(".cut-onboarding-acquire-option");
	assert.equal(await cards.count(), acquisitionSources.length, `${label}: option cards`);
	for (let index = 0; index < acquisitionLabels.length; index += 1) {
		const radio = group.getByRole("radio", { name: acquisitionLabels[index], exact: true });
		assert.equal(await radio.count(), 1, `${label}: radio for ${acquisitionLabels[index]}`);
		assert.equal(await radio.getAttribute("value"), acquisitionSources[index],
			`${label}: radio value for ${acquisitionLabels[index]}`);
	}
	const cardInfo = await cards.evaluateAll((nodes) => nodes.map((node) => {
		const rect = node.getBoundingClientRect();
		const tile = node.querySelector(".cut-onboarding-acquire-icon")?.getBoundingClientRect();
		const mark = node.querySelector(".cut-onboarding-acquire-mark")?.getBoundingClientRect();
		return {
			text: node.querySelector(".cut-onboarding-acquire-label")?.textContent ?? "",
			slugs: node.getAttribute("data-source"),
			height: rect.height,
			width: rect.width,
			iconSvgs: node.querySelectorAll(".cut-onboarding-acquire-icon svg").length,
			checkSvgs: node.querySelectorAll(".cut-onboarding-acquire-mark svg").length,
			tile: tile ? { width: tile.width, height: tile.height } : null,
			mark: mark ? { width: mark.width, height: mark.height } : null,
			fontSize: getComputedStyle(node.querySelector(".cut-onboarding-acquire-label")).fontSize,
			fontWeight: getComputedStyle(node.querySelector(".cut-onboarding-acquire-label")).fontWeight,
		};
	}));
	assert.deepEqual(cardInfo.map((card) => card.text), acquisitionLabels, `${label}: card labels`);
	assert.deepEqual(cardInfo.map((card) => card.slugs), acquisitionSources, `${label}: card sources`);
	for (const card of cardInfo) {
		assert.ok(card.height >= 48 - 0.5, `${label}: card touch target is ${card.height}px tall`);
		assert.ok(card.width > 0, `${label}: card has width`);
		assert.equal(card.iconSvgs, 1, `${label}: each card has one icon svg`);
		assert.equal(card.checkSvgs, 1, `${label}: each card has one check svg`);
		assert.ok(card.tile && Math.abs(card.tile.width - 28) < 0.5 && Math.abs(card.tile.height - 28) < 0.5,
			`${label}: icon tile is ${JSON.stringify(card.tile)}, expected 28×28`);
		assert.ok(card.mark && Math.abs(card.mark.width - 18) < 0.5 && Math.abs(card.mark.height - 18) < 0.5,
			`${label}: radio ring is ${JSON.stringify(card.mark)}, expected 18×18`);
		assert.equal(card.fontSize, "13px", `${label}: card label size`);
		assert.equal(card.fontWeight, "600", `${label}: card label weight`);
	}
	assert.equal(await tour.locator("[data-cut-back]").count(), 1, `${label}: one visible Back control`);
	const skip = tour.getByRole("button", { name: "Skip", exact: true });
	await skip.waitFor({ state: "visible" });
	assert(!(await skip.isDisabled()), `${label}: Skip stays enabled`);
	const continueButton = tour.getByRole("button", { name: "Continue", exact: true });
	await continueButton.waitFor({ state: "visible" });
	assert(await continueButton.isDisabled(), `${label}: Continue starts disabled`);
}
async function assertAcquireBackDestination(destination, label, { selectedSource } = {}) {
	await destination.waitFor({ state: "visible" });
	assert.equal(await destination.evaluate((node) => node.inert), true, `${label}: destination must be inert`);
	assert.equal(await destination.getAttribute("aria-hidden"), "true", `${label}: destination must be aria-hidden`);
	assert.equal(await destination.locator("video").count(), 0, `${label}: destination must not contain video`);
	assert.equal(await destination.locator(
		"button, input, a, [data-demo-toggle], [role='slider'], [role='radiogroup'], [role='radio']",
	).count(), 0, `${label}: destination must not contain controls`);
	assert.equal(await destination.locator("h1").innerText(), "Where did you hear about TapSwoop?",
		`${label}: destination title`);
	await destination.getByText("Choose one, or skip.", { exact: true }).waitFor();
	const cards = destination.locator(".cut-onboarding-acquire-option.is-static");
	assert.equal(await cards.count(), acquisitionSources.length, `${label}: inert static cards`);
	assert.equal(await destination.locator(".cut-onboarding-acquire-option.is-static .cut-onboarding-acquire-icon svg").count(), acquisitionSources.length,
		`${label}: static cards keep their icon svgs`);
	const labels = await destination.locator(".cut-onboarding-acquire-label").allTextContents();
	assert.deepEqual(labels.map((text) => text.trim()), acquisitionLabels, `${label}: static card labels`);
	const selected = destination.locator('.cut-onboarding-acquire-option.is-static[data-selected="true"]');
	if (selectedSource) {
		assert.equal(await selected.count(), 1, `${label}: one selected static card`);
		assert.equal(await selected.getAttribute("data-source"), selectedSource,
			`${label}: selected static card follows the current selection`);
		const styles = await selected.evaluate((node) => {
			const unselected = node.parentElement?.querySelector(
				".cut-onboarding-acquire-option.is-static:not([data-selected])",
			);
			if (!unselected) return null;
			const selectedStyle = getComputedStyle(node);
			const unselectedStyle = getComputedStyle(unselected);
			return {
				selectedBorder: selectedStyle.borderTopColor,
				unselectedBorder: unselectedStyle.borderTopColor,
				selectedBackground: selectedStyle.backgroundColor,
				unselectedBackground: unselectedStyle.backgroundColor,
			};
		});
		assert.ok(styles, `${label}: static selected card styles missing`);
		assert.notEqual(styles.selectedBorder, styles.unselectedBorder,
			`${label}: selected static border differs`);
		assert.notEqual(styles.selectedBackground, styles.unselectedBackground,
			`${label}: selected static background differs`);
	} else {
		assert.equal(await selected.count(), 0, `${label}: no static card selected`);
	}
}
async function startBackPreview(page) {
	await page.evaluate(() => {
		window.__recordlyBackPreview.start(1);
		window.__recordlyBackPreview.progress(0.55);
	});
}
const stageScenes = {
	2: { demo: "cut-demo-focus", label: "Focus" },
	3: { demo: "cut-demo-cut", label: "Cut Room" },
	4: { demo: "cut-demo-account", label: "Account" },
	5: { demo: "cut-demo-ready", label: "Setup" },
};

try {
	await new Promise((resolve, reject) => {
		const timer = setTimeout(() => reject(new Error("Renderer server did not listen")), 6000);
		server.once("error", reject);
		server.once("exit", (code) => reject(new Error(`Renderer server exited: ${code}`)));
		server.stdout.on("data", (chunk) => {
			if (String(chunk).includes("listening")) {
				clearTimeout(timer);
				resolve();
			}
		});
	});
	await mkdir(out, { recursive: true });
	const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHROMIUM_CHANNEL || "chrome" });
	try {
		for (const [width, height] of [[360, 720], [390, 790], [430, 850]]) {
			await withPage(browser, { width, height, label: `${width}×${height}` }, async (page) => {
				const tour = page.locator("[data-tapswoop-onboarding]");
				await assertPage(page, tour, 0);
				assert.equal(await tour.getByRole("heading", { level: 1 }).count(), 1);
				assert.equal(await tour.locator(".cut-onboarding-stage").count(), 0,
					"page 0 uses the compare hero instead of a scene stage");
				assert.equal(await tour.locator("[data-cut-back]").count(), 0, "page 0 has no Back button");
				await assertNoOverflow(page, tour, `${width} welcome`);
				const media = await assertCompareMedia(page, tour, `${width} welcome`, { initialValue: true });
				await assertWelcomeFit(page, tour, `${width}×${height} welcome`);
				const getStarted = tour.getByRole("button", { name: "Get started", exact: true });
				await assertActionInViewport(page, getStarted, `${width} Get started`);
				await page.screenshot({ path: join(out, `tour-1-${width}.png`), animations: "disabled" });
				// Normal muted inline autoplay starts both compare clips; one control pauses and resumes both.
				await waitBothPlaying(page, `${width} autoplay`);
				await page.waitForTimeout(350);
				const playingTimes = await videoTimes(page);
				playingTimes.forEach((time, index) => assert.ok(time > 0, `${width}: compare video ${index} did not advance`));
				assert.ok(Math.abs(playingTimes[0] - playingTimes[1]) <= 0.5,
					`${width}: compare videos drifted apart (${playingTimes[0]} vs ${playingTimes[1]})`);
				await tour.getByRole("button", { name: "Pause demo", exact: true }).waitFor();
				await media.playback.tap();
				await waitBothPaused(page, `${width} pause`);
				await tour.getByRole("button", { name: "Play demo", exact: true }).waitFor();
				const pausedTimes = await videoTimes(page);
				await page.waitForTimeout(250);
				assert.deepEqual(await videoTimes(page), pausedTimes, `${width}: paused compare must hold its frame`);
				await media.playback.tap();
				await waitBothPlaying(page, `${width} resume`);
				await tour.getByRole("button", { name: "Pause demo", exact: true }).waitFor();
				await page.waitForTimeout(250);
				const resumedTimes = await videoTimes(page);
				resumedTimes.forEach((time, index) =>
					assert.ok(time > pausedTimes[index], `${width}: compare video ${index} did not resume`));
				// Drag the compare slider: its accessible value follows the hand.
				await media.slider.scrollIntoViewIfNeeded();
				const beforeValue = Number(await media.slider.getAttribute("aria-valuenow"));
				const box = await media.slider.boundingBox();
				await page.mouse.move(box.x + box.width * 0.5, box.y + box.height * 0.5);
				await page.mouse.down();
				await page.mouse.move(box.x + box.width * 0.72, box.y + box.height * 0.5, { steps: 6 });
				const heldKnob = await page.evaluate(() => {
					const cmp = document.querySelector("[data-tapswoop-onboarding] .cmp");
					const knob = cmp?.querySelector(".cmp-knob");
					return {
						held: cmp?.hasAttribute("data-held") ?? false,
						animationName: knob ? getComputedStyle(knob).animationName : null,
					};
				});
				assert.equal(heldKnob.held, true, `${width}: dragging must mark the compare as held`);
				assert.equal(heldKnob.animationName, "none", `${width}: compare knob nudge hint must pause while held`);
				await page.mouse.up();
				await page.waitForTimeout(120);
				const afterValue = Number(await media.slider.getAttribute("aria-valuenow"));
				assert.notEqual(afterValue, beforeValue, `${width}: dragging the compare must change aria-valuenow`);
				assert.ok(afterValue >= 0 && afterValue <= 100, `${width}: compare value ${afterValue} out of range`);
				// Escape and Android Back are swallowed on page 0.
				await page.keyboard.press("Escape");
				await page.waitForTimeout(250);
				await assertPage(page, tour, 0);
				assert.equal(await page.evaluate(() => window.__recordlyDismissCutRoomOverlay()), true);
				await page.waitForTimeout(150);
				await assertPage(page, tour, 0);
				await getStarted.tap();
				await assertPage(page, tour, 1);
				// Slide 2: Where did you hear about TapSwoop?
				await assertAcquireSlide(page, tour, `${width} acquire`);
				await assertNoOverflow(page, tour, `${width} acquire`);
				await page.screenshot({ path: join(out, `tour-2-${width}.png`), animations: "disabled" });
				// Footer Back returns to Welcome (1/6).
				await tour.locator("[data-cut-back]").tap();
				await assertPage(page, tour, 0);
				assert.equal(await tour.locator("[data-cut-back]").count(), 0, "Back on Welcome is swallowed");
				assert.equal(await tour.locator("video").count(), 2, `${width}: Back from acquire restores the live compare`);
				await getStarted.tap();
				await assertPage(page, tour, 1);
				// Predictive Back on Acquire previews the Welcome compare posters, then commits to Welcome.
				const destination = tour.locator("[data-back-destination]");
				await startBackPreview(page);
				await assertBackDestination(destination, `${width} acquire Back preview`, { comparePoster: true });
				await assertPage(page, tour, 1);
				await page.screenshot({ path: join(out, `tour-back-preview-${width}.png`), animations: "disabled" });
				await page.evaluate(() => window.__recordlyBackPreview.cancel());
				await destination.waitFor({ state: "hidden" });
				await assertPage(page, tour, 1);
				await startBackPreview(page);
				await assertBackDestination(destination, `${width} acquire Back commit`, { comparePoster: true });
				assert.equal(await page.evaluate(() => window.__recordlyDismissCutRoomOverlay()), true,
					"Android Back steps back one tour page");
				await assertPage(page, tour, 0);
				await destination.waitFor({ state: "hidden" });
				assert.equal(await tour.locator("video").count(), 2, "committed Back restores the live compare");
				await getStarted.tap();
				await assertPage(page, tour, 1);
				// Keyboard arrow navigation changes the native radio selection.
				const continueButton = tour.getByRole("button", { name: "Continue", exact: true });
				assert(await continueButton.isDisabled(), `${width} acquire: Continue starts disabled`);
				await tour.locator(".cut-onboarding-acquire-input").first().focus();
				await page.keyboard.press("ArrowDown");
				await page.waitForFunction(() =>
					!document.querySelector("[data-tapswoop-onboarding] button.cut-onboarding-primary")?.disabled);
				assert(await tour.getByRole("radio", { name: "Google Search", exact: true }).isChecked(),
					`${width} acquire: ArrowDown selects the next radio`);
				// Tap Google Play: selection styling and Continue unlock.
				await tour.locator('.cut-onboarding-acquire-option[data-source="play_store"]').tap();
				assert(await tour.getByRole("radio", { name: "Google Play", exact: true }).isChecked(),
					`${width} acquire: Google Play is selected`);
				assert(!(await tour.getByRole("radio", { name: "Google Search", exact: true }).isChecked()),
					`${width} acquire: selection stays single`);
				await page.waitForTimeout(260);
				const selectedStyles = await page.evaluate(() => {
					const root = document.querySelector("[data-tapswoop-onboarding]");
					const selected = root?.querySelector('.cut-onboarding-acquire-option[data-source="play_store"]');
					const unselected = root?.querySelector('.cut-onboarding-acquire-option[data-source="google_search"]');
					const mark = selected?.querySelector(".cut-onboarding-acquire-mark");
					const tile = selected?.querySelector(".cut-onboarding-acquire-icon");
					const otherTile = unselected?.querySelector(".cut-onboarding-acquire-icon");
					if (!root || !selected || !unselected || !mark || !tile || !otherTile) return null;
					const probe = document.createElement("span");
					root.appendChild(probe);
					probe.style.color = "var(--cut-accent)";
					const accent = getComputedStyle(probe).color;
					probe.style.color = "var(--cut-selection)";
					const selection = getComputedStyle(probe).color;
					probe.remove();
					return {
						selectedBorder: getComputedStyle(selected).borderTopColor,
						selectedBackground: getComputedStyle(selected).backgroundColor,
						unselectedBorder: getComputedStyle(unselected).borderTopColor,
						unselectedBackground: getComputedStyle(unselected).backgroundColor,
						selectedMark: getComputedStyle(mark).backgroundColor,
						selectedTile: getComputedStyle(tile).backgroundColor,
						unselectedTile: getComputedStyle(otherTile).backgroundColor,
						accent,
						selection,
					};
				});
				assert.ok(selectedStyles, `${width} acquire: selected styles missing`);
				assert.equal(selectedStyles.selectedBorder, selectedStyles.accent,
					`${width} acquire: selected border uses --cut-accent`);
				assert.equal(selectedStyles.selectedBackground, selectedStyles.selection,
					`${width} acquire: selected background uses --cut-selection`);
				assert.equal(selectedStyles.selectedMark, selectedStyles.accent,
					`${width} acquire: selected radio mark fills with accent`);
				assert.notEqual(selectedStyles.unselectedBorder, selectedStyles.accent,
					`${width} acquire: unselected border stays neutral`);
				assert.notEqual(selectedStyles.unselectedBackground, selectedStyles.selection,
					`${width} acquire: unselected background stays on sheet`);
				assert.equal(selectedStyles.selectedTile, selectedStyles.unselectedTile,
					`${width} acquire: selection does not tint either Google brand tile`);
				assert(!(await continueButton.isDisabled()), `${width} acquire: Continue enables after selection`);
				await assertActionInViewport(page, continueButton, `${width} acquire Continue`);
				await page.screenshot({ path: join(out, `tour-2-${width}.png`), animations: "disabled" });
				if (width === 390) {
					await page.screenshot({ path: join(out, "tour-acquire-390.png"), animations: "disabled" });
				}
				await continueButton.tap();
				await assertPage(page, tour, 2);
				// Slide 3: Focus.
				const scene = stageScenes[2];
				assert.equal(await tour.locator(".cut-onboarding-stage").count(), 1, `${width} Focus: one stage`);
				assert.equal(await tour.locator(".cut-demo").count(), 1, `${width} Focus: one demo scene`);
				assert.equal(await tour.locator(`.${scene.demo}`).count(), 1, `${width} Focus: expected scene`);
				assert.equal(await tour.locator("video").count(), 0, `${width} Focus: no video on later pages`);
				assert.equal(await tour.getByRole("heading", { level: 1 }).innerText(), "The camera follows your taps.");
				await tour.getByText("250 ms before every tap", { exact: true }).waitFor();
				await tour.getByText("Steady 1.5× framing on every tap", { exact: true }).waitFor();
				assert.equal(await tour.locator(".cut-demo-zoom-badge").innerText(), "1.5×");
				await tour.locator(".cut-demo-tap").waitFor();
				await tour.locator(".cut-demo-crop").waitFor();
				await assertNoOverflow(page, tour, `${width} Focus`);
				await page.screenshot({ path: join(out, `tour-3-${width}.png`), animations: "disabled" });
				// Predictive Back from Focus previews Acquire as inert static cards, then commits to it.
				await startBackPreview(page);
				await assertAcquireBackDestination(destination, `${width} Focus Back preview`, { selectedSource: "play_store" });
				await assertPage(page, tour, 2);
				await page.screenshot({ path: join(out, `tour-back-preview-acquire-${width}.png`), animations: "disabled" });
				await page.evaluate(() => window.__recordlyBackPreview.cancel());
				await destination.waitFor({ state: "hidden" });
				await assertPage(page, tour, 2);
				await startBackPreview(page);
				await assertAcquireBackDestination(destination, `${width} Focus Back commit`, { selectedSource: "play_store" });
				assert.equal(await page.evaluate(() => window.__recordlyDismissCutRoomOverlay()), true,
					"Android Back steps from Focus to Acquire");
				await assertPage(page, tour, 1);
				await destination.waitFor({ state: "hidden" });
				assert(await tour.getByRole("radio", { name: "Google Play", exact: true }).isChecked(),
					`${width} acquire: selection survives Back`);
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 2);
				const acquisitionEvents = await page.evaluate(() =>
					window.__tourTest.events.filter(([name]) => name === "onboarding_acquisition"));
				assert.equal(acquisitionEvents.length, 1, `${width}: onboarding_acquisition fires once per session`);
				assert.deepEqual(acquisitionEvents[0][1], { source: "play_store" });
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 3);
				// Slide 4: Cut Room.
				const cutScene = stageScenes[3];
				assert.equal(await tour.locator(".cut-onboarding-stage").count(), 1, `${width} Cut Room: one stage`);
				assert.equal(await tour.locator(".cut-demo").count(), 1, `${width} Cut Room: one demo scene`);
				assert.equal(await tour.locator(`.${cutScene.demo}`).count(), 1, `${width} Cut Room: expected scene`);
				assert.equal(await tour.locator("video").count(), 0, `${width} Cut Room: no video on later pages`);
				await assertNoOverflow(page, tour, `${width} Cut Room`);
				await page.screenshot({ path: join(out, `tour-4-${width}.png`), animations: "disabled" });
				assert.equal(await tour.getByRole("heading", { level: 1 }).innerText(), "Cut it in the Cut Room.");
				assert.equal(await tour.locator(".cut-demo-lane-track i").count(), 3);
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 4);
				// Slide 5: Account.
				const accountScene = stageScenes[4];
				assert.equal(await tour.locator(".cut-onboarding-stage").count(), 1, `${width} Account: one stage`);
				assert.equal(await tour.locator(".cut-demo").count(), 1, `${width} Account: one demo scene`);
				assert.equal(await tour.locator(`.${accountScene.demo}`).count(), 1, `${width} Account: expected scene`);
				assert.equal(await tour.locator("video").count(), 0, `${width} Account: no video on later pages`);
				await assertNoOverflow(page, tour, `${width} Account`);
				await page.screenshot({ path: join(out, `tour-5-${width}.png`), animations: "disabled" });
				assert.equal(await tour.getByRole("heading", { level: 1 }).innerText(), "Your account, your recordings.");
				const account = tour.locator(".cut-onboarding-account");
				await account.waitFor();
				const google = account.getByRole("button", { name: /Google/ });
				await google.waitFor();
				assert(await google.isDisabled(), "Google sign-in must be disabled when unconfigured");
				await account.getByText("not available yet", { exact: false }).waitFor();
				const skipSignIn = account.getByRole("button", { name: "Continue without signing in", exact: true });
				assert(!(await skipSignIn.isDisabled()), "Continue without signing in stays available");
				const accountContinue = tour.getByRole("button", { name: "Continue", exact: true });
				assert(!(await accountContinue.isDisabled()),
					"Unavailable Google sign-in must not trap onboarding");
				await assertActionInViewport(page, accountContinue, `${width} account Continue`);
				await accountContinue.tap();
				await assertPage(page, tour, 5);
				// Slide 6: Setup.
				const readyScene = stageScenes[5];
				assert.equal(await tour.locator(".cut-onboarding-stage").count(), 1, `${width} Setup: one stage`);
				assert.equal(await tour.locator(".cut-demo").count(), 1, `${width} Setup: one demo scene`);
				assert.equal(await tour.locator(`.${readyScene.demo}`).count(), 1, `${width} Setup: expected scene`);
				assert.equal(await tour.locator("video").count(), 0, `${width} Setup: no video on later pages`);
				await assertNoOverflow(page, tour, `${width} Setup`);
				const ready = tour.locator(".cut-onboarding-permissions");
				await ready.waitFor();
				await ready.getByText("Tap focus", { exact: true }).waitFor();
				await ready.getByText("Optional. TapSwoop uses Android's Accessibility service", { exact: false }).waitFor();
				await ready.getByText("Confirm", { exact: true }).waitFor();
				assert((await ready.getByText(/Optional\./).count()) > 0, "Tap focus copy must state it is optional");
				assert.equal(await tour.getByRole("button", { name: "Skip", exact: true }).count(), 0,
					"Onboarding must not offer Skip on Setup");
				const start = tour.getByRole("button", { name: "Start recording", exact: true });
				const explore = tour.getByRole("button", { name: "Explore library", exact: true });
				assert(await start.isDisabled(), "Start recording must wait for required setup");
				assert(await explore.isDisabled(), "Explore library must wait for required setup");
				await tour.getByRole("button", { name: "Finish setup later", exact: true }).waitFor();
				await ready.getByRole("button", { name: "Allow microphone", exact: true }).tap();
				await ready.getByText("Allowed", { exact: true }).waitFor();
				assert(await start.isDisabled(), "Tap focus is still required");
				assert.equal(await page.evaluate(() => window.__tourTest.microphone), true);
				await page.evaluate(() => document.dispatchEvent(new Event("visibilitychange")));
				await page.waitForTimeout(700);
				await assertPage(page, tour, 5);
				await ready.getByRole("button", { name: "Turn on tap focus", exact: true }).tap();
				await ready.getByText("On", { exact: true }).waitFor();
				assert.equal(await page.evaluate(() => window.__tourTest.openedSettings), 1);
				assert(await start.isDisabled(), "Screen sharing confirmation is still required");
				await ready.getByRole("button", { name: "Confirm screen sharing for each take", exact: true }).tap();
				await ready.getByText("Confirmed", { exact: true }).waitFor();
				assert.equal(await page.evaluate((key) => localStorage.getItem(`setting:${key}`), screenConfirmedKey), "true");
				assert(!(await start.isDisabled()), "Start recording unlocks after all three checks");
				assert(!(await explore.isDisabled()), "Explore library unlocks after all three checks");
				await assertActionInViewport(page, start, `${width} Start recording`);
				await assertActionInViewport(page, explore, `${width} Explore library`);
				await page.screenshot({ path: join(out, `tour-6-ready-${width}.png`), animations: "disabled" });
				await start.tap();
				await tour.waitFor({ state: "hidden" });
				await page.waitForFunction(() => window.__tourTest.hud === 1);
				await page.locator(".cut-dashboard").waitFor({ state: "visible" });
				assert.equal(await page.evaluate((key) => localStorage.getItem(`setting:${key}`), seenKey), "true");
				assert.equal(await page.evaluate((key) => localStorage.getItem(`setting:${key}`), acquisitionSubmittedKey), "true",
					"first-run Continue/Skip persists the acquisition submitted marker");
				const events = await page.evaluate(() => window.__tourTest.events);
				const acquisitions = events.filter(([name]) => name === "onboarding_acquisition");
				assert.equal(acquisitions.length, 1, "onboarding_acquisition fires exactly once on first run");
				assert.equal(acquisitions[0][1].source, "play_store");
				const completed = events.filter(([name]) => name === "onboarding_completed");
				assert.equal(completed.length, 1, "onboarding_completed fires once");
				assert.equal(completed[0][1].start_recording, "true");
				const steps = events.filter(([name]) => name === "onboarding_step").map(([, params]) => params.step);
				const allowedSteps = ["record", "acquisition", "focus", "cut_room", "account", "setup"];
				assert.ok(steps.every((step) => allowedSteps.includes(step)),
					`unexpected onboarding_step (${steps.join(",")})`);
				for (const expected of allowedSteps) {
					assert.ok(steps.includes(expected), `missing onboarding_step ${expected} (${steps.join(",")})`);
				}
				// Seen completion suppresses the tour across reloads.
				await page.reload();
				await page.locator(".cut-dashboard").waitFor({ state: "visible" });
				await page.waitForTimeout(1100);
				assert.equal(await page.locator("[data-tapswoop-onboarding]").count(), 0,
					"seen tour must not repeat on reload");
				// The onboarding event replays the tour from page 0 and re-includes Acquire.
				await page.evaluate(() => window.dispatchEvent(new Event("recordly:tapswoop-onboarding")));
				await assertPage(page, tour, 0);
				assert.equal(await tour.getByRole("button", { name: "Skip", exact: true }).count(), 0);
				await tour.getByRole("button", { name: "Get started", exact: true }).tap();
				await assertPage(page, tour, 1);
				await assertAcquireSlide(page, tour, `${width} event replay acquire`);
				await tour.getByRole("button", { name: "Skip", exact: true }).tap();
				await assertPage(page, tour, 2);
				const eventReplayEvents = await page.evaluate(() => window.__tourTest.events);
				assert.equal(eventReplayEvents.filter(([name]) => name === "onboarding_acquisition").length, 0,
					"event replay Skip must not emit acquisition analytics");
				await page.reload();
				await page.locator(".cut-dashboard").waitFor({ state: "visible" });
				await page.waitForTimeout(1100);
				assert.equal(await page.locator("[data-tapswoop-onboarding]").count(), 0,
					"event replay must not reset seen state");
				// Settings -> Recording -> Take the tour replays the same restored tour, including Acquire.
				const home = page.locator(".cut-dashboard");
				await home.getByRole("button", { name: "Settings", exact: true }).tap();
				const settings = page.getByRole("dialog", { name: "Settings", exact: true });
				await settings.getByRole("tab", { name: "Recording", exact: true }).tap();
				await settings.getByRole("button", { name: "Take the tour", exact: true }).tap();
				await assertPage(page, tour, 0);
				assert.equal(await tour.getByRole("button", { name: "Skip", exact: true }).count(), 0);
				// A replay keeps the earlier screen-sharing acknowledgement and re-shows Acquire at 2/6.
				const replayGetStarted = tour.getByRole("button", { name: "Get started", exact: true });
				await replayGetStarted.tap();
				await assertPage(page, tour, 1);
				await assertAcquireSlide(page, tour, `${width} Settings replay acquire`);
				await tour.getByRole("button", { name: "Skip", exact: true }).tap();
				await assertPage(page, tour, 2);
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 3);
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 4);
				await tour.getByRole("button", { name: "Continue", exact: true }).tap();
				await assertPage(page, tour, 5);
				await tour.locator(".cut-onboarding-permissions").getByText("Confirmed", { exact: true }).waitFor();
				const replayEvents = await page.evaluate(() => window.__tourTest.events);
				assert.equal(replayEvents.filter(([name]) => name === "onboarding_acquisition").length, 0,
					"Settings replay must not emit acquisition analytics");
				const replaySteps = replayEvents.filter(([name]) => name === "onboarding_step").map(([, params]) => params.step);
				for (const expected of allowedSteps) {
					assert.ok(replaySteps.includes(expected), `replay missing onboarding_step ${expected} (${replaySteps.join(",")})`);
				}
				console.log(`${width} × ${height}: compare hero, six pages incl. acquire, setup gating, finish, replay, event replay, Back preview and Settings replay passed.`);
			});
		}
		for (const [width, height] of [[390, 844], [360, 740]]) {
			await withPage(browser, { width, height, label: `${width}×${height} welcome fit` }, async (page) => {
				const tour = page.locator("[data-tapswoop-onboarding]");
				await assertPage(page, tour, 0);
				await assertNoOverflow(page, tour, `${width}×${height} welcome`);
				await assertCompareMedia(page, tour, `${width}×${height} welcome`, { initialValue: true });
				const metrics = await assertWelcomeFit(page, tour, `${width}×${height} welcome`);
				const getStarted = tour.getByRole("button", { name: "Get started", exact: true });
				await assertActionInViewport(page, getStarted, `${width}×${height} Get started`);
				await page.screenshot({ path: join(out, `tour-welcome-fit-${width}x${height}.png`), animations: "disabled" });
				console.log(`${width} × ${height}: welcome compare ${Math.round(metrics.compare.width)}×${Math.round(metrics.compare.height)} fits fully above the footer without scroll; ${Math.round(metrics.knob.width)}px knob animates (${metrics.knobAnimationName}).`);
			});
		}
		await withPage(browser, {
			width: 360, height: 640, largeText: true, label: "360×640 large text",
		}, async (page) => {
			const tour = page.locator("[data-tapswoop-onboarding]");
			await assertPage(page, tour, 0);
			await assertNoOverflow(page, tour, "large-text welcome");
			const slider = tour.getByRole("slider", { name: "Image compare" });
			await slider.waitFor({ state: "visible" });
			const getStarted = tour.getByRole("button", { name: "Get started", exact: true });
			await assertActionInViewport(page, getStarted, "large-text Get started");
			const scroll = tour.locator(".cut-onboarding-scroll");
			const scrollMetrics = await scroll.evaluate((node) => ({ scrollHeight: node.scrollHeight, clientHeight: node.clientHeight }));
			assert.ok(scrollMetrics.scrollHeight > scrollMetrics.clientHeight,
				"large-text welcome is expected to scroll vertically");
			// The slider stays reachable in the vertical scroll column and lands fully in view.
			await slider.scrollIntoViewIfNeeded();
			const sliderBox = await slider.boundingBox();
			const viewport = page.viewportSize();
			assert.ok(sliderBox && sliderBox.x >= -1 && sliderBox.y >= -1 &&
				sliderBox.x + sliderBox.width <= viewport.width + 1 &&
				sliderBox.y + sliderBox.height <= viewport.height + 1,
				`large-text compare slider is not in the viewport after scroll: ${JSON.stringify(sliderBox)}`);
			await assertActionInViewport(page, getStarted, "large-text Get started after scroll");
			await page.screenshot({ path: join(out, "tour-large-text-welcome-360.png"), animations: "disabled" });
			await assertCompareMedia(page, tour, "large-text welcome");
			console.log("360 × 640 with 200% text scale: Get started stays visible and the compare slider is reachable without horizontal overflow.");
		});
		await withPage(browser, {
			reducedMotion: "reduce", label: "reduced motion",
		}, async (page) => {
			const tour = page.locator("[data-tapswoop-onboarding]");
			await assertPage(page, tour, 0);
			const media = await assertCompareMedia(page, tour, "reduced motion");
			const reducedKnob = await page.evaluate(() => {
				const knob = document.querySelector("[data-tapswoop-onboarding] .cmp-knob");
				return knob ? getComputedStyle(knob).animationName : null;
			});
			assert.equal(reducedKnob, "none", "reduced motion must disable the compare knob nudge hint");
			const state = await page.evaluate(() =>
				[...document.querySelectorAll("[data-tapswoop-onboarding] video")].map((video) => ({
					paused: video.paused, time: video.currentTime,
				})),
			);
			for (const [index, entry] of state.entries()) {
				assert.equal(entry.paused, true, `reduced motion video ${index} must start on its poster`);
				assert.ok(entry.time < 0.05, `reduced motion video ${index} started at ${entry.time}s`);
			}
			await tour.getByRole("button", { name: "Play demo", exact: true }).waitFor();
			await page.screenshot({ path: join(out, "tour-reduced-390.png"), animations: "disabled" });
			await media.playback.tap();
			await waitBothPlaying(page, "reduced Play");
			await page.waitForTimeout(300);
			const played = await videoTimes(page);
			played.forEach((time, index) => assert.ok(time > 0, `reduced motion video ${index} did not play after Play`));
			await media.playback.tap();
			await waitBothPaused(page, "reduced Pause");
			const pausedAt = await videoTimes(page);
			await page.waitForTimeout(220);
			assert.deepEqual(await videoTimes(page), pausedAt, "reduced paused compare must hold its frame");
			// Acquire card entrance animations stay off under reduced motion.
			await tour.getByRole("button", { name: "Get started", exact: true }).tap();
			await assertPage(page, tour, 1);
			await assertAcquireSlide(page, tour, "reduced motion acquire");
			const acquireAnimations = await page.evaluate(() =>
				[...document.querySelectorAll("[data-tapswoop-onboarding] .cut-onboarding-acquire-option")]
					.map((node) => getComputedStyle(node).animationName),
			);
			assert.deepEqual(acquireAnimations, acquisitionSources.map(() => "none"),
				"reduced motion must stop acquire card entrance animations");
			// Skip advances without a selection.
			await tour.getByRole("button", { name: "Skip", exact: true }).tap();
			await assertPage(page, tour, 2);
			const animations = await page.evaluate(() => {
				const tap = document.querySelector("[data-tapswoop-onboarding] .cut-demo-tap");
				const crop = document.querySelector("[data-tapswoop-onboarding] .cut-demo-crop");
				return {
					tap: tap ? getComputedStyle(tap).animationName : null,
					crop: crop ? getComputedStyle(crop).animationName : null,
				};
			});
			assert.equal(animations.tap, "none", "reduced motion must stop the tap demo animation");
			assert.equal(animations.crop, "none", "reduced motion must stop the crop demo animation");
			await tour.getByRole("button", { name: "Continue", exact: true }).tap();
			await assertPage(page, tour, 3);
			const trackAnimations = await page.evaluate(() =>
				[...document.querySelectorAll("[data-tapswoop-onboarding] .cut-demo-lane-track i")]
					.map((node) => getComputedStyle(node).animationName),
			);
			assert.deepEqual(trackAnimations, ["none", "none", "none"], "reduced motion must stop track reveal animations");
			console.log("Reduced motion starts the compare on posters until Play, then controls real playback; acquire and scene animations stay off.");
		});
		await withPage(browser, { theme: "dark", label: "dark theme" }, async (page) => {
			const tour = page.locator("[data-tapswoop-onboarding]");
			await assertPage(page, tour, 0);
			assert.equal(await page.locator("html").getAttribute("data-theme"), "dark");
			const background = await tour.evaluate((node) => getComputedStyle(node).backgroundColor);
			assert.equal(background, "rgb(24, 35, 39)", "dark onboarding must use the Cut Room ground color");
			await assertNoOverflow(page, tour, "dark welcome");
			await assertCompareMedia(page, tour, "dark welcome");
			await page.screenshot({ path: join(out, "tour-dark-390.png"), animations: "disabled" });
			console.log("Dark theme keeps the onboard surface on the Cut Room ground color.");
		});
	} finally {
		await browser.close();
	}
} finally {
	server.kill();
}
