/**
 * Android host adapter — loaded by TapSwoopServer immediately before bridge.js.
 *
 * `__tapswoopHost` is the object injected with WebView.addJavascriptInterface.
 * Its calls are synchronous across the bridge (JNI call from the JS thread), so
 * we expose it as the three primitives bridge.js expects and nothing more.
 *
 * This file is deliberately tiny: bridge.js stays platform-neutral and testable
 * in Chrome, and this stays trivially auditable.
 */
(function () {
	"use strict";

	var host = window.__tapswoopHost;
	if (!host) {
		return;
	}

	// Tier 1.1 — durable `localStorage` across cold starts. The loopback
	// port is ephemeral, so every launch is a new origin and Chromium scopes
	// the previous run's storage away. The native host mirrors each mutation
	// into app-private preferences; here we seed the fresh origin from that
	// snapshot (React has not mounted yet — this file loads before it) and
	// then mirror every later mutation back. Only `window.localStorage`
	// mirrors: the wrappers sit on the shared `Storage.prototype`, so the
	// identity check inside is what keeps `sessionStorage` untouched.
	//
	// Every native (synchronous JNI) call below can throw — a dead host
	// binding, a failed preferences write. Mirroring must never throw
	// into the app's own localStorage call, but it must not fail silently
	// either: log the first failure per context so it reaches logcat.
	var loggedStorageFailures = {};
	function logStorageMirrorFailure(context, error) {
		if (loggedStorageFailures[context]) return;
		loggedStorageFailures[context] = true;
		try {
			if (typeof console !== "undefined" && console && (console.warn || console.error)) {
				var log = console.warn || console.error;
				log.call(
					console,
					"[bridge] web storage mirror failed (" + context + "):",
					error && error.message ? error.message : error,
				);
			}
		} catch (_) {}
	}

	try {
		if (typeof host.readWebStorageSnapshot === "function" &&
			typeof Storage !== "undefined" && window.localStorage) {
			var localStorageRef = window.localStorage;
			var originalSetItem = Storage.prototype.setItem;
			var originalRemoveItem = Storage.prototype.removeItem;
			var originalClear = Storage.prototype.clear;
			function migrateStorageKey(key) {
				if (key === "recordly_custom_fonts") return "tapswoop_custom_fonts";
				if (key.indexOf("recordly.tapswoop.onboarding.") === 0) {
					return "tapswoop.onboarding." + key.slice("recordly.tapswoop.onboarding.".length);
				}
				if (key.indexOf("recordly.tapswoop.") === 0) {
					return "tapswoop." + key.slice("recordly.tapswoop.".length);
				}
				if (key.indexOf("recordly.") === 0) return "tapswoop." + key.slice("recordly.".length);
				if (key.indexOf("recordly_") === 0) return "tapswoop_" + key.slice("recordly_".length);
				return key;
			}
			function migrateStorageValue(value) {
				return String(value)
					.split(".recordly.json").join(".tapswoop.json")
					.split(".recordly-session.json").join(".tapswoop-session.json");
			}
			try {
				var snapshot = JSON.parse(String(host.readWebStorageSnapshot() || "{}"));
				if (snapshot && typeof snapshot === "object") {
					Object.keys(snapshot).forEach(function (key) {
						try {
							var targetKey = migrateStorageKey(key);
							var value = migrateStorageValue(snapshot[key]);
							if (localStorageRef.getItem(targetKey) === null) {
								originalSetItem.call(localStorageRef, targetKey, value);
							}
							if (targetKey !== key) {
								if (typeof host.setWebStorageItem === "function") {
									host.setWebStorageItem(targetKey, value);
								}
								if (typeof host.removeWebStorageItem === "function") {
									host.removeWebStorageItem(key);
								}
							}
						} catch (error) {
							logStorageMirrorFailure("seed", error);
						}
					});
				}
			} catch (error) {
				// A malformed snapshot must not block the mirror below.
				logStorageMirrorFailure("snapshot", error);
			}
			function mirrorWrapper(original, mirror, apply, context) {
				if (!mirror || !original || original.__tapswoopWebStorageMirror) return;
				try {
					var wrapped = function () {
						var result = original.apply(this, arguments);
						if (this === localStorageRef) {
							try { apply(mirror, arguments); } catch (error) {
								logStorageMirrorFailure(context || "mirror", error);
							}
						}
						return result;
					};
					wrapped.__tapswoopWebStorageMirror = true;
					return wrapped;
				} catch (error) {
					logStorageMirrorFailure((context || "mirror") + " install", error);
					return null;
				}
			}
			if (typeof host.setWebStorageItem === "function") {
				var setWrapper = mirrorWrapper(originalSetItem, host.setWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]), String(args[1]));
				}, "setItem");
				if (setWrapper) {
					try { Storage.prototype.setItem = setWrapper; } catch (error) {
						logStorageMirrorFailure("setItem install", error);
					}
				}
			}
			if (typeof host.removeWebStorageItem === "function") {
				var removeWrapper = mirrorWrapper(originalRemoveItem, host.removeWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]));
				}, "removeItem");
				if (removeWrapper) {
					try { Storage.prototype.removeItem = removeWrapper; } catch (error) {
						logStorageMirrorFailure("removeItem install", error);
					}
				}
			}
			if (typeof host.clearWebStorage === "function") {
				var clearWrapper = mirrorWrapper(originalClear, host.clearWebStorage, function (mirror) {
					mirror.call(host);
				}, "clear");
				if (clearWrapper) {
					try { Storage.prototype.clear = clearWrapper; } catch (error) {
						logStorageMirrorFailure("clear install", error);
					}
				}
			}
		}
	} catch (error) {
		// Storage unavailable on this origin: keep the native behavior.
		logStorageMirrorFailure("unavailable", error);
	}

	// Android Back is a navigation stack, not an app exit:
	//   1. Onboarding is mandatory; Back steps to the previous page.
	//   2. An open account menu or dropdown/listbox closes.
	//   3. The top Cut Room overlay closes (Settings sheet, drawer, inline
	//      crop/tools, aspect picker, export menu, rename field, search,
	//      selection toolbar).
	//   4. A visible modal/dialog above the editor closes.
	//   5. On the editor, Back opens Home (the same as the Home button).
	//   6. On Home with nothing open, Back falls through so Android exits.
	// An active export intercepts Back earlier in the stack (see backTarget):
	// it can dismiss the cancel confirmation, or request it, but never abort
	// an export unconfirmed.
	// Escape is the renderer's own dismissal path; the close/back buttons are
	// fallbacks for surfaces that do not listen for it (e.g. HeroUI backdrop
	// siblings).
	var backTextInputSelector =
		"input:not([type]), input[type='text'], input[type='search'], " +
		"input[type='email'], input[type='number'], input[type='tel'], " +
		"input[type='url'], input[type='password'], textarea";

	function backIsVisible(element) {
		// HeroUI also assigns alertdialog to transient status toasts. A toast
		// must never swallow the first Back press or impersonate a confirmation.
		if (!element || element.closest(".toast") || !element.getClientRects().length ||
			element.closest("[data-back-destination], [data-exiting], [data-cut-exiting]")) return false;
		// Opening overlays fade in from opacity 0, so opacity alone is not
		// "hidden"; mounted-but-exiting overlays are identified by their state
		// attribute (and pointer-events) instead.
		if (element.hasAttribute("data-exiting") || element.hasAttribute("data-cut-exiting")) return false;
		var style = window.getComputedStyle(element);
		return style.display !== "none" && style.visibility !== "hidden" &&
			style.pointerEvents !== "none";
	}

	function backLastVisible(selector, root) {
		var scope = root || document;
		var elements = scope.querySelectorAll(selector);
		for (var index = elements.length - 1; index >= 0; index -= 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backFirstVisible(root, selector) {
		if (!root) return null;
		var elements = root.querySelectorAll(selector);
		for (var index = 0; index < elements.length; index += 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backClick(element) {
		if (!element) return false;
		element.click();
		return true;
	}

	function backEscape(element) {
		if (!element) return false;
		var event = new KeyboardEvent("keydown", {
			key: "Escape",
			code: "Escape",
			keyCode: 27,
			which: 27,
			bubbles: true,
			cancelable: true,
		});
		element.dispatchEvent(event);
		return event.defaultPrevented;
	}

	// Back targets are matched only on locale-independent hooks
	// (data-slot / data-cut-* / data-export-cancel / ARIA roles): visible
	// button text and aria-labels are localized, so matching English
	// labels ('Close', 'Cancel') would silently stop working in other
	// languages. Surfaces without a structural close hook still dismiss
	// through the role="dialog" Escape path below.
	function backModalTarget(homeVisible) {
		var triggers = document.querySelectorAll(
			"[data-slot='modal-close-trigger'], [data-slot='modal-close'], " +
				"[data-cut-close], [data-cut-back]",
		);
		for (var index = triggers.length - 1; index >= 0; index -= 1) {
			var trigger = triggers[index];
			if (!backIsVisible(trigger)) continue;
			if (trigger.closest(".dashboard-surface.cut-dashboard")) continue;
			// Surfaces behind an open Home belong to the surface it replaced.
			if (homeVisible && trigger.closest(".cut-editor")) continue;
			return trigger;
		}
		var dialogs = document.querySelectorAll("[role='dialog'], [role='alertdialog']");
		for (var dialogIndex = dialogs.length - 1; dialogIndex >= 0; dialogIndex -= 1) {
			var dialog = dialogs[dialogIndex];
			if (!backIsVisible(dialog)) continue;
			if (dialog.classList.contains("dashboard-surface")) continue;
			if (homeVisible && dialog.closest(".cut-editor")) continue;
			return dialog;
		}
		return null;
	}

	function backCloseModal(target) {
		if (target.matches("[role='dialog'], [role='alertdialog']")) {
			backEscape(backFirstVisible(target, backTextInputSelector) || target);
			return true;
		}
		return backClick(target);
	}

	function backCloseOverlay(overlay, homeVisible) {
		var direct = backFirstVisible(overlay, "[data-cut-close], [data-cut-back]");
		if (backClick(direct)) return true;
		// Dialogs rendered inside the overlay (webcam crop, crop ratio) carry
		// the standard modal close trigger.
		var ownClose = backFirstVisible(
			overlay,
			"[data-slot='modal-close-trigger'], [data-slot='modal-close']",
		);
		if (backClick(ownClose)) return true;
		// The inline rename field closes on Escape in its own input handler.
		var input = backFirstVisible(overlay, backTextInputSelector);
		if (input) {
			backEscape(input);
			return true;
		}
		// Popovers (Export, Aspect) own a dialog/body inside the overlay.
		var dialog = backFirstVisible(
			overlay,
			"[role='dialog'], [data-slot='dialog'], .aspect-ratio-picker__body",
		);
		if (dialog) {
			// Dispatch on a descendant so `.contents`'s `onKeyDownCapture`
			// handler (popover.tsx) and React Aria's wrapper handler fire;
			// Escape on the outer dialog element itself can miss both.
			var escapeTarget = document.activeElement &&
				dialog.contains(document.activeElement) &&
				document.activeElement !== dialog
				? document.activeElement
				: backFirstVisible(dialog, "button, [href], input, select, textarea, [tabindex]:not([tabindex='-1'])") || dialog;
			backEscape(escapeTarget);
			return true;
		}
		// Settings and the library drawer attach `data-cut-overlay` to the
		// backdrop; their close trigger is a sibling, so use the top modal's.
		var modal = backModalTarget(homeVisible);
		if (modal) return backCloseModal(modal);
		backEscape(overlay);
		return true;
	}

	// Resolve the same target for a gesture and a button press. Only commit
	// dispatches clicks/Escape: a cancelled peek must not save, seek or blur.
	function backTarget() {
		// Onboarding is mandatory, but its steps still navigate: the first
		// page swallows Back; later pages step back the same as its Back button.
		var onboarding = backLastVisible("[data-tapswoop-onboarding]");
		if (onboarding) {
			var onboardingBack = backFirstVisible(onboarding, "[data-cut-back]");
			return { node: onboarding, kind: onboardingBack ? "tour" : "blocked",
				dismiss: function () { backClick(onboardingBack); } };
		}

		var accountTrigger = backLastVisible(".cut-account-trigger[aria-expanded='true']");
		if (accountTrigger) return {
			node: accountTrigger.closest(".cut-account-menu").querySelector(".cut-account-card") || accountTrigger,
			dismiss: function () { backClick(accountTrigger); },
		};

		// Dropdowns and listboxes (sort, folder options, language) dismiss
		// before the sheet underneath them.
		var menu = backLastVisible("[role='menu'], [role='listbox']");
		if (menu) {
			var menuFocus = document.activeElement && menu.contains(document.activeElement)
				? document.activeElement
				: menu;
			return { node: menu.closest(".cut-menu-popover") || menu,
				dismiss: function () { if (!backEscape(menuFocus)) backEscape(menu); } };
		}

		// Tier 1.4: an active export is never aborted by a bare Back. With
		// the cancel-confirmation alertdialog open, Back dismisses only
		// that confirmation and the export continues. Without it, Back
		// asks for the confirmation via the export card's Cancel control
		// (which opens it), or — if no such control is mounted — swallows
		// the press. Either way one Back cannot kill an export unconfirmed.
		var exportNode = backLastVisible("[data-export-active='true']");
		if (exportNode) {
			var exportConfirm = backLastVisible("[role='alertdialog']");
			if (exportConfirm) {
				// The confirmation is a stacked modal above the export popover:
				// preview/dismiss its outer backdrop wrapper, and prefer the
				// explicit "Keep exporting" action over a bare Escape.
				var confirmOuter =
					exportConfirm.closest("[data-slot='modal-backdrop'], .modal__backdrop") ||
					exportConfirm.closest("[role='dialog']") || exportConfirm;
				var keepExporting = backFirstVisible(exportConfirm, "[data-cut-close]") ||
					backFirstVisible(confirmOuter, "[data-cut-close]");
				return { node: confirmOuter,
					dismiss: function () {
						if (!backClick(keepExporting)) backCloseModal(exportConfirm);
					} };
			}
			var exportCancel = null;
			try {
				if (exportNode.matches && exportNode.matches("[data-export-cancel]")) {
					exportCancel = exportNode;
				}
			} catch (_) {}
			if (!exportCancel) {
				exportCancel = backFirstVisible(exportNode, "[data-export-cancel]");
			}
			// Blocked for the gesture: no slide-away preview while an export
			// runs. The commit still clicks Cancel, which only opens the
			// confirmation — one Back can never abort an export unconfirmed.
			if (exportCancel) return { node: exportNode, kind: "blocked",
				dismiss: function () { backClick(exportCancel); } };
			return { node: exportNode, kind: "blocked", dismiss: function () {} };
		}

		var home = backLastVisible(".dashboard-surface.cut-dashboard");
		// Do not dismiss the editor through a still-closing page.
		if (document.querySelector(".dashboard-page-overlay[data-exiting], .cut-export-page[data-closing]")) {
			return { kind: "blocked", dismiss: function () {} };
		}
		var overlays = [];
		var candidates = document.querySelectorAll("[data-cut-overlay]");
		for (var index = 0; index < candidates.length; index += 1) {
			var candidate = candidates[index];
			if (!backIsVisible(candidate)) continue;
			if (candidate.closest("[data-tapswoop-onboarding]")) continue;
			// Editor panels behind Home belong to the surface Home replaced.
			if (home && candidate.closest(".cut-editor")) continue;
			overlays.push(candidate);
		}
		var top = overlays[overlays.length - 1];
		if (top) return { node: top, dismiss: function () { backCloseOverlay(top, Boolean(home)); } };

		// Dialogs opened over Home (account settings, feedback, pricing,
		// announcements, version picker) dismiss even without a Cut Room
		// overlay marker; the Home shell itself has no close trigger.
		var modal = backModalTarget(Boolean(home));
		if (modal) return { node: modal.closest(".modal__backdrop, [role='dialog'], [role='alertdialog']") || modal,
			dismiss: function () { backCloseModal(modal); } };

		if (!home) {
			var header = document.querySelector(".editor-header");
			var editorHome = header
				? backFirstVisible(header.querySelector(".editor-header-start") || header, "button")
				: null;
			if (editorHome) return { node: editorHome.closest(".cut-editor"), kind: "home",
				dismiss: function () { backClick(editorHome); } };
		}
		return null;
	}

	var preview = null;
	function mountDestination(kind) {
		window.dispatchEvent(new CustomEvent("tapswoop-back-preview", { detail: kind }));
	}

	function clearPreview(state) {
		if (preview !== state) return;
		preview = null;
		state.animations.forEach(function (animation) { animation.cancel(); });
		state.node.removeAttribute("data-back-source");
		if (state.kind) mountDestination(null);
	}

	function previewProgress(state) {
		var animation = state.animations[0];
		var time = animation && animation.currentTime;
		if (typeof time === "number" && isFinite(time)) {
			return Math.min(1, Math.max(0, time / 1000));
		}
		return state.progress;
	}

	function settlePreview(commit) {
		var state = preview;
		if (state.committing) return;
		state.committing = commit;
		state.settling = true;
		var settleId = (state.settleId = (state.settleId || 0) + 1);
		// A cancel animation can still be moving when the gesture commits, so
		// read the animation's actual position instead of the last drag sample.
		var progress = previewProgress(state);
		state.progress = progress;
		var remaining = commit ? 1 - progress : progress;
		var duration = state.reduce ? 60 : 60 + remaining * 90;
		state.animations.forEach(function (animation) {
			animation.playbackRate = (commit ? 1 : -1) * 1000 * remaining / duration;
			if (remaining) animation.play();
		});
		function finish() {
			if (preview !== state || state.settleId !== settleId) return;
			if (commit) {
				// Never dismiss the next screen if the original target disappeared.
				var current = backTarget();
				if (current && current.node === state.node && current.kind === state.kind) {
					state.node.setAttribute("data-back-committed", "");
					current.dismiss();
					// React Aria may keep an exiting sheet mounted for its usual
					// reverse animation. Keep it hidden instead of replaying it.
					window.setTimeout(function () { state.node.removeAttribute("data-back-committed"); }, 350);
				}
			}
			clearPreview(state);
		}
		if (!remaining) finish();
		// A cancelled/interrupted animation rejects its `finished` promise
		// (AbortError). Settling must still complete — finish() re-checks
		// the live Back target before dismissing and always clears the
		// preview — so a rejection settles exactly like a fulfilment
		// instead of stranding the preview (and eating the Back press).
		else Promise.all(state.animations.map(function (a) { return a.finished; })).then(finish, finish);
	}

	window.__tapswoopBackPreview = {
		start: function (direction) {
			if (preview && preview.committing) return;
			if (preview) clearPreview(preview);
			var target = backTarget();
			if (!target || !target.node || target.kind === "blocked") return;
			var node = target.node;
			var reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
			var state = preview = { node: node, kind: target.kind, progress: 0, animations: [], reduce: reduce };
			var sign = direction === -1 ? -1 : 1;
			function track(element, from, to) {
				if (!element) return;
				var animation = element.animate(Array.isArray(from) ? from : [from, to], { duration: 1000, fill: "both" });
				animation.pause();
				animation.currentTime = 0;
				state.animations.push(animation);
			}
			node.setAttribute("data-back-source", "");
			if (target.kind) {
				mountDestination(target.kind);
				var destination = document.querySelector("[data-back-destination]");
				var source = target.kind === "tour" ? node.querySelector(".cut-onboarding-page:not([inert])") : node;
				if (reduce) {
					track(destination, { opacity: 0 }, { opacity: 1 });
					track(source, { opacity: 1 }, { opacity: 0 });
				} else if (target.kind === "home") {
					// Keep the gesture reversible, even past the visual handoff.
					// Short travel and a quick fade-through avoid dragging an entire
					// translucent video across a second screen of text.
					track(source, [
						{ translate: "0% 0", scale: 1, opacity: 1 },
						{ offset: .48, translate: sign * 4 + "% 0", scale: .95, opacity: 1 },
						{ translate: sign * 8 + "% 0", scale: .90, opacity: 0 },
					]);
					track(destination, [
						{ translate: -sign * 3 + "% 0", opacity: .65 },
						{ translate: "0% 0", opacity: 1 },
					]);
				} else {
					track(destination, { translate: -sign * 9 + "% 0", opacity: .72 }, { translate: "0% 0", opacity: 1 });
					track(source, { translate: "0% 0", scale: 1 }, { translate: sign * 100 + "% 0", scale: .96 });
				}
			} else {
				var panel = node.querySelector(".cut-motion-panel") || node;
				var drawer = panel.classList.contains("cut-drawer-container");
				var vertical = panel.matches(".cut-inline-inspector, .cut-motion-panel") && !drawer;
				var distance = panel.matches(".cut-export-page") ? 24 : 8;
				track(node, { opacity: 1 }, { opacity: 0 });
				if (!reduce) track(panel, { translate: "0 0" }, {
					translate: vertical ? "0 22px" : (drawer ? -28 : sign * distance) + "px 0",
				});
			}
		},
		progress: function (progress) {
			if (!preview || preview.settling) return;
			// Finish the fade-through near mid-swipe. Normalize the animation
			// clock too, so release never waits on frames that are already still.
			var end = preview.kind === "home" && !preview.reduce ? .46 : 1;
			preview.progress = Math.min(1, Math.max(0, progress / end));
			preview.animations.forEach(function (a) { a.currentTime = preview.progress * 1000; });
		},
		cancel: function () {
			if (preview && !preview.settling) settlePreview(false);
		},
	};

	window.__tapswoopDismissCutRoomOverlay = function () {
		// A commit during a cancel animation reverses from wherever that
		// animation currently is; an already-committing preview stays put.
		if (preview) {
			if (!preview.committing) settlePreview(true);
			return true;
		}
		var target = backTarget();
		if (!target) return false;
		target.dismiss();
		return true;
	};

	// Android can only show the launcher during a swipe if our callback is
	// already disabled at gesture start. Watch navigation changes, not video
	// frames, slider styles or the editor playhead.
	if (typeof host.setHomeAtRoot === "function") {
		var lastRoot = false;
		var rootCheckPending = false;
		var navigationNodes = ".cut-dashboard, [data-cut-overlay], [role='dialog'], [role='alertdialog'], [role='menu'], [role='listbox']";
		function checkRoot() {
			rootCheckPending = false;
			if (!lastRoot && document.querySelector("[data-tapswoop-onboarding]")) return;
			var root = Boolean(backLastVisible(".cut-dashboard") && !backTarget());
			if (root === lastRoot) return;
			lastRoot = root;
			host.setHomeAtRoot(root);
		}
		function navigationChange(node) {
			return node.nodeType === 1 && (node.matches(navigationNodes) || node.querySelector(navigationNodes));
		}
		function watchNavigation() {
			new MutationObserver(function (records) {
				if (rootCheckPending) return;
				for (var record of records) {
					if (record.type !== "attributes" &&
						!Array.prototype.some.call(record.addedNodes, navigationChange) &&
						!Array.prototype.some.call(record.removedNodes, navigationChange)) continue;
					rootCheckPending = true;
					requestAnimationFrame(checkRoot);
					break;
				}
			}).observe(document.body, { childList: true, subtree: true,
				attributeFilter: ["data-cut-overlay", "aria-expanded", "data-exiting"] });
			checkRoot();
		}
		if (document.body) watchNavigation();
		else document.addEventListener("DOMContentLoaded", watchNavigation, { once: true });
	}

	// The recorder uses Android's default microphone through AudioRecord.
	// WebView device labels otherwise trigger a getUserMedia request, whose
	// denial leaves the upstream microphone picker empty. Preserve browser
	// cameras while presenting the input that the native recorder actually uses.
	var mediaDevices = window.navigator && window.navigator.mediaDevices;
	if (mediaDevices && typeof mediaDevices.enumerateDevices === "function") {
		try {
			var inputs = JSON.parse(host.getSync("getAndroidMediaDevices", "[]"));
			if (Array.isArray(inputs) && inputs.length > 0) {
				var enumerate = mediaDevices.enumerateDevices.bind(mediaDevices);
				mediaDevices.enumerateDevices = async function () {
					var browserDevices = await enumerate().catch(function () { return []; });
					return browserDevices.filter(function (device) { return device.kind !== "audioinput"; })
						.concat(inputs.map(function (input) {
							return Object.assign({}, input, { toJSON: function () { return Object.assign({}, input); } });
						}));
				};
			}
		} catch (_) {
			// Older hosts keep the browser's device enumeration.
		}
	}

	// The HUD bar is a desktop row: a 120px source selector plus record, mic,
	// countdown, home and hide controls. At phone widths it is wider than the
	// viewport and is right-aligned, so the record button starts off-screen
	// (measured: 449px bar at x=-38 on a 411px viewport). Android records the
	// display and exposes one synthetic source, so the selector is not a choice
	// here. Cap the bar and let it scroll horizontally; the record control is
	// first, so it stays on screen. Injected from the host adapter to keep
	// upstream `src/` untouched. Scope to the HUD document so this wins over
	// the desktop CSS module even when that stylesheet is inserted later.
	var HUD_STYLE_ID = "tapswoop-android-hud";
	if (typeof document !== "undefined" && !document.getElementById(HUD_STYLE_ID)) {
		var hudStyle = document.createElement("style");
		hudStyle.id = HUD_STYLE_ID;
		hudStyle.textContent = [
			"@media (max-width: 520px) {",
			"  html.hud-overlay-window [data-hud-surface] {",
			"    max-width: calc(100vw - 16px);",
			"    gap: 6px;",
			"    padding: 6px 8px;",
			"    overflow-x: auto;",
			"    overflow-y: hidden;",
			"    scrollbar-width: none;",
			"    touch-action: pan-x;",
			"  }",
			"  html.hud-overlay-window [data-hud-surface]::-webkit-scrollbar { display: none; }",
			"}",
		].join("\n");
		(document.head || document.documentElement).appendChild(hudStyle);
	}

	window.__tapswoopNative = {
		invoke: function (id, method, argsJson) {
			// Serialize the session's lifecycle transitions on the JS bridge thread.
			// The general worker pool can finish a quick stop before its start.
			if (method === "setExportInProgress" && typeof host.setExportActive === "function") {
				// A native failure here must reach the caller as a failure:
				// bridge.js turns the reject into `{success:false}` for this
				// mutating method. Reporting success would leave the export
				// session believing foreground protection is on when the
				// service was never started (or never stopped).
				function rejectExportActive(error) {
					var message = error && error.message ? String(error.message) : String(error || "setExportActive failed");
					try {
						if (typeof console !== "undefined" && console && console.warn) {
							console.warn("[bridge] setExportActive failed:", message);
						}
					} catch (_) {}
					if (typeof window.__tapswoopNativeReject === "function") {
						window.__tapswoopNativeReject(String(id), message);
					} else if (typeof window.__tapswoopNativeResolve === "function") {
						window.__tapswoopNativeResolve(
							String(id),
							JSON.stringify({ __error: message }),
						);
					}
				}
				var active = false;
				try {
					var parsed = JSON.parse(argsJson);
					active = Array.isArray(parsed) && parsed[0] === true;
				} catch (error) {
					rejectExportActive(error);
					return;
				}
				try {
					host.setExportActive(active);
				} catch (error) {
					rejectExportActive(error);
					return;
				}
				if (typeof window.__tapswoopNativeResolve === "function") {
					window.__tapswoopNativeResolve(String(id), '{"success":true}');
				}
				return;
			}
			host.invoke(String(id), String(method), String(argsJson));
		},
		getSync: function (method, argsJson) {
			var raw = host.getSync(String(method), String(argsJson));
			return raw === undefined || raw === null ? null : String(raw);
		},
		subscribe: function (channel) {
			host.subscribe(String(channel));
		},
	};
})();
