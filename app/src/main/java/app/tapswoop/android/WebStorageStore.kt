package app.tapswoop.android

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * Durable backing store for the renderer's `window.localStorage`.
 *
 * The loopback server listens on an ephemeral port (`ServerSocket(0)` in
 * [TapSwoopServer]), so every cold start is a *new origin* and Chromium
 * correctly scopes the old port's `localStorage` away from the new one.
 * Keeping the port fixed would risk collisions and stale-server takeover, so
 * instead the app mirrors every `localStorage` mutation into these
 * app-private preferences (`bridge/android.js` does the mirroring) and seeds
 * the fresh origin from [snapshot] before React mounts.
 *
 * Size guards keep a runaway or hostile renderer from bloating the
 * preferences file: `SharedPreferences` has no hard limit, but an oversized
 * XML store would slow every read and could fail writes wholesale. Oversized
 * mutations are dropped (the in-page value still works for the session)
 * rather than truncating anyone's data silently.
 */
class WebStorageStore(context: Context) {

    private val prefs = context.applicationContext.let { app ->
        LegacyStoreMigration.migrateWebStorage(app)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Running total of stored chars (keys + string values), maintained
     * incrementally by every mutation so writes never rescan [prefs.all].
     * `-1` means "not yet computed": the first write derives it from the
     * persisted prefs with the same formula the old per-write scan used, so
     * totals (and therefore accept/refuse decisions) are unchanged.
     * Guarded by this instance's monitor (all entry points synchronized).
     */
    private var totalChars = -1

    /** The whole store as one JSON object string (`"{}"` when empty). */
    @Synchronized
    fun snapshot(): String {
        val body = JSONObject()
        for ((key, value) in prefs.all) {
            if (value is String) body.put(key, value)
        }
        return body.toString()
    }

    @Synchronized
    fun setItem(key: String, value: String) {
        if (key.isEmpty() || key.length > MAX_KEY_CHARS) return
        if (value.length > MAX_VALUE_CHARS) {
            Log.w(TAG, "refusing oversized web-storage value for key '${key.take(64)}' (${value.length} chars)")
            return
        }
        val currentTotal = totalCharsLocked()
        val replacedChars = storedCharsFor(key)
        val nextTotal = currentTotal - replacedChars + key.length + value.length
        if (nextTotal > MAX_TOTAL_CHARS) {
            Log.w(TAG, "refusing web-storage write over the ${MAX_TOTAL_CHARS}-char budget")
            return
        }
        prefs.edit().putString(key, value).apply()
        totalChars = nextTotal
    }

    @Synchronized
    fun removeItem(key: String) {
        if (key.isEmpty()) return
        val removedChars = storedCharsFor(key)
        prefs.edit().remove(key).apply()
        if (totalChars >= 0) {
            totalChars = (totalChars - removedChars).coerceAtLeast(0)
        }
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
        totalChars = 0
    }

    /**
     * The tracked total, derived from the persisted prefs on first use with
     * the exact accounting the previous per-write scan applied (every key,
     * plus the length of string values only).
     */
    private fun totalCharsLocked(): Int {
        if (totalChars < 0) {
            var total = 0
            for ((existingKey, existingValue) in prefs.all) {
                total += existingKey.length + (existingValue as? String)?.length.orZero()
            }
            totalChars = total
        }
        return totalChars
    }

    /**
     * Chars currently stored under [key] with the same accounting as
     * [totalCharsLocked]: key + string-value length, key alone for a
     * non-string entry, 0 when absent. One lookup, never a full scan.
     */
    private fun storedCharsFor(key: String): Int {
        if (!prefs.contains(key)) return 0
        val value = runCatching { prefs.getString(key, null) }.getOrNull()
        return key.length + value?.length.orZero()
    }

    private fun Int?.orZero(): Int = this ?: 0

    private companion object {
        const val TAG = "WebStorageStore"
        const val PREFS_NAME = "tapswoop_web_storage"
        const val MAX_KEY_CHARS = 1024
        const val MAX_VALUE_CHARS = 256 * 1024
        const val MAX_TOTAL_CHARS = 2 * 1024 * 1024
    }
}
