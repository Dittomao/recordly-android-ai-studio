package app.recordly.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.TextView

/**
 * Prominent disclosure shown before Android's Accessibility settings, as
 * Google Play requires for apps using an AccessibilityService.
 *
 * Tap focus is powered by an Android `AccessibilityService`
 * ([TouchTelemetry] / `TelemetryService`): it only *observes* taps and
 * window/view bounds while the user records in other apps, so TapSwoop can
 * add automatic zooms to the recording. It never reads screen content,
 * passwords or typed text, and it never controls other apps. All tap data
 * stays on the device, and Tap focus is entirely optional — recordings work
 * without it.
 *
 * This dialog is the only route from the app into
 * [Settings.ACTION_ACCESSIBILITY_SETTINGS]: the "Agree & open Settings"
 * button is what launches it. "Not now" simply dismisses. The Privacy
 * Policy link opens the hosted policy in the user's browser.
 *
 * Callers (the bridge's accessibility-permission methods and the recorder
 * setup overlay) invoke [open] from any thread; the dialog itself is always
 * shown on the activity's UI thread, and is a no-op (returning `false`) when
 * the activity is finishing or destroyed.
 */
object TapFocusDisclosure {
    private const val TAG = "TapFocusDisclosure"

    /** Hosted privacy policy (Firebase Hosting `tapswoop-android`). */
    internal const val PRIVACY_POLICY_URL = "https://tapswoop-android.web.app/privacy"

    private val lock = Any()

    @Volatile
    private var showingDialog: AlertDialog? = null

    /**
     * Shows the disclosure on [activity]. Returns `true` when the dialog was
     * presented (or is already on screen); `false` when the activity cannot
     * show it (finishing/destroyed, or the window token is unavailable), in
     * which case no navigation happens and the caller must not claim the
     * user was asked.
     */
    fun open(activity: Activity): Boolean {
        if (activity.isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)) {
            return false
        }
        synchronized(lock) {
            if (showingDialog?.isShowing == true) return true
        }
        var presented = false
        activity.runOnUiThread {
            if (activity.isFinishing ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)
            ) {
                return@runOnUiThread
            }
            presented = showDialog(activity)
        }
        // runOnUiThread executes inline when already on the UI thread, so
        // `presented` is exact there. From a background thread the dialog is
        // merely scheduled: report it as presented (the activity was usable
        // when checked above) rather than blocking the caller to find out.
        val onUiThread = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        return if (onUiThread) {
            presented || showingDialog?.isShowing == true
        } else {
            true
        }
    }

    private fun showDialog(activity: Activity): Boolean {
        val dialog = runCatching {
            AlertDialog.Builder(activity)
                .setTitle("Turn on Tap focus")
                .setView(disclosureMessage(activity))
                .setNegativeButton("Not now") { dialog, _ -> dialog.dismiss() }
                .setPositiveButton("Agree & open Settings") { dialog, _ ->
                    dialog.dismiss()
                    openAccessibilitySettings(activity)
                }
                .setOnDismissListener {
                    synchronized(lock) {
                        if (showingDialog?.isShowing != true) showingDialog = null
                    }
                }
                .create()
        }.onFailure { error ->
            Log.w(TAG, "could not build the Tap focus disclosure", error)
        }.getOrNull() ?: return false

        synchronized(lock) { showingDialog = dialog }
        dialog.setOnShowListener {
            synchronized(lock) { showingDialog = dialog }
        }
        return runCatching {
            dialog.show()
            true
        }.onFailure { error ->
            Log.w(TAG, "could not show the Tap focus disclosure", error)
            synchronized(lock) { if (showingDialog === dialog) showingDialog = null }
        }.getOrDefault(false)
    }

    /**
     * The disclosure body with a clickable Privacy Policy link. Built as a
     * view (rather than `setMessage`) so the link span reliably receives
     * taps inside the dialog.
     */
    private fun disclosureMessage(activity: Activity): TextView {
        val text = SpannableStringBuilder()
            .append(
                "TapSwoop uses an Android Accessibility service for Tap focus. " +
                    "While you record, it only observes where you tap and the bounds " +
                    "of windows and views, so TapSwoop can add automatic zoom to your " +
                    "recordings.\n\n" +
                    "It never reads the content on your screen, passwords or anything " +
                    "you type, and it never controls other apps. Tap data stays on " +
                    "this device and is never uploaded.\n\n" +
                    "Tap focus is optional: you can record without it and add zooms " +
                    "yourself in the editor.\n\n",
            )
        val linkStart = text.length
        text.append("Read the Privacy Policy")
        val linkEnd = text.length
        text.setSpan(
            object : ClickableSpan() {
                override fun onClick(view: View) {
                    openPrivacyPolicy(activity)
                }
            },
            linkStart,
            linkEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )

        val paddingPx = (16 * activity.resources.displayMetrics.density).toInt()
        return TextView(activity).apply {
            this.text = text
            movementMethod = LinkMovementMethod.getInstance()
            setTextColor(themeTextColor(activity))
            textSize = 15f
            setPadding(paddingPx, paddingPx / 2, paddingPx, paddingPx / 2)
            // The dialog stays up until the user chooses; the link hands off
            // to the browser without dismissing it.
            isFocusable = false
        }
    }

    private fun themeTextColor(activity: Activity): Int {
        val typed = TypedValue()
        val resolved = activity.theme.resolveAttribute(android.R.attr.textColorPrimary, typed, true)
        return if (resolved) typed.data else android.graphics.Color.BLACK
    }

    /** Launches Accessibility settings. Only reachable from the dialog's affirmative button. */
    private fun openAccessibilitySettings(activity: Activity) {
        if (activity.isFinishing ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)
        ) {
            return
        }
        runCatching {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure { error ->
            Log.w(TAG, "could not open Accessibility settings", error)
        }
    }

    private fun openPrivacyPolicy(activity: Activity) {
        val uri = runCatching { Uri.parse(PRIVACY_POLICY_URL) }.getOrNull() ?: return
        // Same external-URL policy the WebView navigation uses: https to a
        // non-loopback host only.
        if (!ExternalUrlPolicy.shouldOpenExternally(uri.scheme, uri.host, isForMainFrame = true)) {
            Log.w(TAG, "privacy policy URL refused by the external URL policy")
            return
        }
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }.onFailure { error ->
            Log.w(TAG, "could not open the privacy policy", error)
        }
    }
}
