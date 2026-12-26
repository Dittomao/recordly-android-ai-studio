package app.tapswoop.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * `getAppSetting` / `setAppSetting` storage.
 *
 * The four synchronous bridge methods read through here. Values are JSON-encoded
 * so that objects (editor preferences, export history) round-trip unchanged.
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = run {
        val app = context.applicationContext
        LegacyStoreMigration.migrateSettingsStore(app)
        app.getSharedPreferences("tapswoop.settings", Context.MODE_PRIVATE)
    }

    fun found(key: String): Boolean = prefs.contains(key)

    fun get(key: String): Any? {
        val raw = prefs.getString(key, null) ?: return null
        return decode(raw)
    }

    fun set(key: String, value: Any?) {
        if (value == null || value == JSONObject.NULL) {
            prefs.edit().remove(key).apply()
            return
        }
        prefs.edit().putString(key, encode(value)).apply()
    }

    enum class ClaimResult { CLAIMED, ALREADY_CLAIMED, UNAVAILABLE }

    /**
     * Durable, synchronous one-shot claim (used by the first-export in-app
     * review prompt). The marker is committed before the caller calls Play so a
     * process kill or retry can never request the review flow twice.
     */
    fun claimOnce(key: String): ClaimResult = synchronized(CLAIM_LOCK) {
        if (prefs.contains(key)) return ClaimResult.ALREADY_CLAIMED
        val persisted = prefs.edit().putString(key, encode(true)).commit()
        if (persisted) ClaimResult.CLAIMED else ClaimResult.UNAVAILABLE
    }

    /** Raw JSON for a key, or `null` when absent. Used by the sync transport. */
    fun getJson(key: String): String? = prefs.getString(key, null)

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    private fun encode(value: Any?): String = when (value) {
        null -> "null"
        is JSONObject, is JSONArray -> value.toString()
        is String -> JSONObject.quote(value)
        is Boolean, is Int, is Long, is Double, is Float -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun decode(raw: String): Any? = try {
        val parsed = JSONTokener(raw).nextValue()
        if (parsed == JSONObject.NULL) null else parsed
    } catch (error: JSONException) {
        raw
    }

    companion object {
        const val PREF_THEME = "tapswoop.theme"

        /**
         * "Hide recording controls from captured video"
         * (`get-`/`set-hud-overlay-capture-protection`).
         *
         * Read by [MainActivity] when capture starts and written by the bridge,
         * so the key lives here rather than in either of them.
         */
        const val PREF_HUD_CAPTURE_PROTECTION = "tapswoop.hud.captureProtection"

        /** Recording device preferences shared between the bridge and Sileo setup. */
        const val PREF_RECORDING = "tapswoop.recording.preferences"

        /** Durable once-per-install marker for the first-export in-app review prompt. */
        const val PREF_IN_APP_REVIEW_REQUESTED = "tapswoop.inAppReview.requested"
        const val KEY_MICROPHONE_ENABLED = "microphoneEnabled"
        const val KEY_SYSTEM_AUDIO_ENABLED = "systemAudioEnabled"
        const val KEY_CAMERA_ENABLED = "cameraEnabled"

        /**
         * "Keep the front-camera preview bubble visible (burned in) while
         * recording instead of hiding it and recording a separate webcam
         * track". Defaults to `false`: the historical behaviour (hide the
         * preview, write `<take>-webcam.mp4` / `<take>-webcam.json`) is kept
         * untouched for every existing install.
         */
        const val KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING = "showCameraPreviewWhileRecording"
        const val KEY_CAMERA_SHAPE = "cameraShape"
        const val KEY_CAMERA_CENTER_X = "cameraCenterX"
        const val KEY_CAMERA_CENTER_Y = "cameraCenterY"
        const val KEY_HUD_CENTER_X = "hudCenterX"
        const val KEY_HUD_CENTER_Y = "hudCenterY"

        /**
         * Process-wide lock: multiple components (bridge, Sileo overlay, camera
         * bubble, capture service, activity) each construct their own
         * SettingsStore, so a per-instance monitor would not prevent a
         * read-modify-write race on [PREF_RECORDING].
         */
        private val RECORDING_PREFS_LOCK = Any()

        /** Serializes one-shot claims across SettingsStore instances. */
        private val CLAIM_LOCK = Any()
    }

    fun mergeRecordingPreference(key: String, value: Any?) {
        mergeRecordingPreferences(mapOf(key to value))
    }

    fun mergeRecordingPreferences(values: Map<String, Any?>) {
        if (values.isEmpty()) return
        synchronized(RECORDING_PREFS_LOCK) {
            val current = get(PREF_RECORDING)
            val merged = if (current is JSONObject) JSONObject(current.toString()) else JSONObject()
            for ((key, value) in values) merged.put(key, value ?: JSONObject.NULL)
            set(PREF_RECORDING, merged)
        }
    }

    fun mergeRecordingPreferences(patch: JSONObject) {
        synchronized(RECORDING_PREFS_LOCK) {
            val current = get(PREF_RECORDING)
            val merged = if (current is JSONObject) JSONObject(current.toString()) else JSONObject()
            val keys = patch.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                merged.put(key, patch.opt(key) ?: JSONObject.NULL)
            }
            set(PREF_RECORDING, merged)
        }
    }

    fun preferredMicrophoneEnabled(defaultValue: Boolean = true): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return defaultValue
        return if (stored.has(KEY_MICROPHONE_ENABLED)) {
            stored.optBoolean(KEY_MICROPHONE_ENABLED, defaultValue)
        } else {
            defaultValue
        }
    }

    /** Device (internal) playback audio capture via AudioPlaybackCapture. */
    fun preferredSystemAudioEnabled(defaultValue: Boolean = true): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return defaultValue
        return if (stored.has(KEY_SYSTEM_AUDIO_ENABLED)) {
            stored.optBoolean(KEY_SYSTEM_AUDIO_ENABLED, defaultValue)
        } else {
            defaultValue
        }
    }

    fun setSystemAudioEnabled(enabled: Boolean) {
        mergeRecordingPreference(KEY_SYSTEM_AUDIO_ENABLED, enabled)
    }

    /** Camera bubble is opt-in: screen-only recording stays the default. */
    fun preferredCameraEnabled(): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return false
        return stored.optBoolean(KEY_CAMERA_ENABLED, false)
    }

    /**
     * Burn the live camera preview into the take instead of recording a
     * separate webcam track. Opt-in and off by default; see
     * [KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING].
     */
    fun preferredShowCameraPreviewWhileRecording(): Boolean {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return false
        return stored.optBoolean(KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING, false)
    }

    fun setShowCameraPreviewWhileRecording(enabled: Boolean) {
        mergeRecordingPreference(KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING, enabled)
    }

    fun preferredCameraShape(): String {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return "CIRCLE"
        return stored.optString(KEY_CAMERA_SHAPE, "CIRCLE").ifBlank { "CIRCLE" }
    }

    /** Bubble centre as fractions of the display, or null before first drag. */
    fun cameraCenter(): Pair<Float, Float>? {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return null
        if (!stored.has(KEY_CAMERA_CENTER_X) || !stored.has(KEY_CAMERA_CENTER_Y)) return null
        val x = stored.optDouble(KEY_CAMERA_CENTER_X, Double.NaN).toFloat()
        val y = stored.optDouble(KEY_CAMERA_CENTER_Y, Double.NaN).toFloat()
        return if (x.isFinite() && y.isFinite()) x to y else null
    }

    fun setCameraCenter(xFraction: Float, yFraction: Float) {
        if (!xFraction.isFinite() || !yFraction.isFinite()) return
        mergeRecordingPreferences(
            mapOf(
                KEY_CAMERA_CENTER_X to xFraction.toDouble(),
                KEY_CAMERA_CENTER_Y to yFraction.toDouble(),
            ),
        )
    }

    /** Recording HUD position as display fractions, or null before first drag. */
    fun hudCenter(): Pair<Float, Float>? {
        val stored = get(PREF_RECORDING) as? JSONObject ?: return null
        if (!stored.has(KEY_HUD_CENTER_X) || !stored.has(KEY_HUD_CENTER_Y)) return null
        val x = stored.optDouble(KEY_HUD_CENTER_X, Double.NaN).toFloat()
        val y = stored.optDouble(KEY_HUD_CENTER_Y, Double.NaN).toFloat()
        return if (x.isFinite() && y.isFinite()) x to y else null
    }

    fun setHudCenter(xFraction: Float, yFraction: Float) {
        if (!xFraction.isFinite() || !yFraction.isFinite()) return
        mergeRecordingPreferences(
            mapOf(
                KEY_HUD_CENTER_X to xFraction.toDouble(),
                KEY_HUD_CENTER_Y to yFraction.toDouble(),
            ),
        )
    }
}
