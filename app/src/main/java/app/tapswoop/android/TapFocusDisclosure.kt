package app.tapswoop.android

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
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
 * The card follows the Cut Room palette (sheet/ink/muted/accent in light and
 * dark), uses explicit colours rather than theme attributes so text is always
 * legible, caps its scrollable message area with the action buttons kept
 * pinned below, and wraps the message so 200% font scaling still scrolls
 * instead of clipping.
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
    private var showingDialog: Dialog? = null

    private data class Palette(
        val sheet: Int,
        val inset: Int,
        val rule: Int,
        val ink: Int,
        val muted: Int,
        val accent: Int,
        val primary: Int,
        val primaryInk: Int,
    )

    private val darkPalette = Palette(
        sheet = 0xFF222F34.toInt(),
        inset = 0xFF2B3B41.toInt(),
        rule = 0xFF40545B.toInt(),
        ink = 0xFFEBF3F4.toInt(),
        muted = 0xFFB2C7CC.toInt(),
        accent = 0xFF9AD4DD.toInt(),
        primary = 0xFFB2DCE1.toInt(),
        primaryInk = 0xFF112C32.toInt(),
    )

    private val lightPalette = Palette(
        sheet = 0xFFFFFFFF.toInt(),
        inset = 0xFFF0F5F5.toInt(),
        rule = 0xFFD5E0E2.toInt(),
        ink = 0xFF152429.toInt(),
        muted = 0xFF4B6269.toInt(),
        accent = 0xFF165D6B.toInt(),
        primary = 0xFF163940.toInt(),
        primaryInk = 0xFFFFFFFF.toInt(),
    )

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
        val onUiThread = Looper.myLooper() == Looper.getMainLooper()
        return if (onUiThread) {
            presented || showingDialog?.isShowing == true
        } else {
            true
        }
    }

    private fun paletteFor(activity: Activity): Palette {
        val night = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (night) darkPalette else lightPalette
    }

    private fun showDialog(activity: Activity): Boolean {
        val palette = paletteFor(activity)
        val dialog = runCatching { buildDialog(activity, palette) }.onFailure { error ->
            Log.w(TAG, "could not build the Tap focus disclosure", error)
        }.getOrNull() ?: return false

        synchronized(lock) { showingDialog = dialog }
        dialog.setOnDismissListener {
            synchronized(lock) {
                if (showingDialog === dialog) showingDialog = null
            }
        }
        return runCatching {
            dialog.show()
            val metrics = activity.resources.displayMetrics
            val width = minOf((metrics.widthPixels - dp(activity, 40)).coerceAtLeast(dp(activity, 240)), dp(activity, 420))
            dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            true
        }.onFailure { error ->
            Log.w(TAG, "could not show the Tap focus disclosure", error)
            synchronized(lock) { if (showingDialog === dialog) showingDialog = null }
        }.getOrDefault(false)
    }

    private fun buildDialog(activity: Activity, palette: Palette): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(buildContent(activity, palette, dialog))
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setDimAmount(0.62f)
            window.setGravity(Gravity.CENTER)
            window.decorView.setPadding(0, 0, 0, 0)
        }
        return dialog
    }

    private fun buildContent(activity: Activity, palette: Palette, dialog: Dialog): View {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val card = GradientDrawable().apply {
            cornerRadius = dp(26).toFloat()
            setColor(palette.sheet)
            setStroke(dp(1).coerceAtLeast(1), palette.rule)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = card
            elevation = dp(16).toFloat()
            setPadding(dp(24), dp(22), dp(24), dp(18))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val eyebrow = TextView(activity).apply {
            text = "TAP FOCUS"
            setTextColor(palette.accent)
            textSize = 11f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        root.addView(eyebrow)

        val title = TextView(activity).apply {
            text = "Turn on Tap focus"
            setTextColor(palette.ink)
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(0, dp(6), 0, dp(12))
        }
        root.addView(title)

        val body = TextView(activity).apply {
            setTextColor(palette.ink)
            textSize = 15f
            setLineSpacing(dp(3).toFloat(), 1f)
            includeFontPadding = false
            text = disclosureBody(palette)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
            isFocusable = false
        }

        val screenHeight = activity.resources.displayMetrics.heightPixels
        val maxBodyHeight = minOf((screenHeight * 0.45f).toInt(), dp(380)).coerceAtLeast(dp(140))
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxBodyHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val primary = dialogButton(
            activity,
            label = "Agree & open Settings",
            textColor = palette.primaryInk,
            background = roundedBackground(activity, palette.primary, dp(16)),
            rippleColor = palette.primaryInk,
            minHeightDp = 52,
        ) {
            dialog.dismiss()
            openAccessibilitySettings(activity)
        }
        root.addView(
            primary,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            },
        )

        val secondary = dialogButton(
            activity,
            label = "Not now",
            textColor = palette.ink,
            background = roundedBackground(activity, palette.inset, dp(16)),
            rippleColor = palette.ink,
            minHeightDp = 48,
        ) { dialog.dismiss() }
        root.addView(
            secondary,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
        return root
    }

    private fun dialogButton(
        activity: Activity,
        label: String,
        textColor: Int,
        background: GradientDrawable,
        rippleColor: Int,
        minHeightDp: Int,
        onClick: () -> Unit,
    ): Button {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val ripple = RippleDrawable(
            ColorStateList.valueOf((rippleColor and 0x00FFFFFF) or 0x33000000),
            background,
            null,
        )
        return Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(textColor)
            includeFontPadding = false
            minHeight = dp(minHeightDp)
            minWidth = 0
            minimumHeight = dp(minHeightDp)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            this.background = ripple
            stateListAnimator = null
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBackground(activity: Activity, color: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

    /**
     * The disclosure body with a clickable Privacy Policy link. Built with
     * explicit palette colours (never theme attributes) so every paragraph is
     * legible against the card in both light and dark themes.
     */
    private fun disclosureBody(palette: Palette): SpannedString {
        val text = SpannableStringBuilder()
        text.append(
            "TapSwoop uses Android's Accessibility service to notice where you " +
                "tap while you record, so it can add automatic zoom to your videos.",
        )
        text.append("\n\n")
        val bullets = listOf(
            "Only observes tap locations and window/view bounds",
            "Never reads screen text, passwords or typed input",
            "Never controls other apps",
            "Tap data stays on this device",
        )
        bullets.forEachIndexed { index, bullet ->
            if (index > 0) text.append("\n")
            val start = text.length
            text.append("•")
            text.setSpan(ForegroundColorSpan(palette.accent), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append("  ")
            text.append(bullet)
        }
        text.append("\n\n")
        val optionalStart = text.length
        text.append("Tap focus is optional. You can record without it and add zooms yourself in the editor.")
        text.setSpan(
            ForegroundColorSpan(palette.muted),
            optionalStart,
            text.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        text.append("\n\n")
        val linkStart = text.length
        text.append("Read the Privacy Policy")
        val linkEnd = text.length
        text.setSpan(
            object : ClickableSpan() {
                override fun onClick(view: View) {
                    openPrivacyPolicy(view.context as? Activity ?: return)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = palette.accent
                    ds.isUnderlineText = true
                }
            },
            linkStart,
            linkEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return SpannedString(text)
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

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
