package app.tapswoop.android

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File

/**
 * One-way migration of the pre-rename app data.
 *
 * Earlier TapSwoop builds stored preferences under `recordly.*` names.
 * The rename keeps every existing install's settings, project library,
 * current-project pointer and renderer localStorage by copying old entries
 * into the new stores once, then clearing the old store files.
 *
 * Legacy strings only exist here (and in the accepted legacy suffixes) so
 * the rest of the app can use the TapSwoop names exclusively.
 */
internal object LegacyStoreMigration {
    private const val TAG = "LegacyStoreMigration"

    private const val LEGACY_SETTINGS = "recordly.settings"
    private const val LEGACY_PROJECTS = "recordly.projects"
    private const val LEGACY_WEB_STORAGE = "recordly_web_storage"

    private const val NEW_SETTINGS = "tapswoop.settings"
    private const val NEW_PROJECTS = "tapswoop.projects"
    private const val NEW_WEB_STORAGE = "tapswoop_web_storage"

    private const val LEGACY_BODY_SUFFIX = ".recordly.json"
    const val NEW_BODY_SUFFIX = ".tapswoop.json"
    private const val LEGACY_SESSION_SUFFIX = ".recordly-session.json"
    const val NEW_SESSION_SUFFIX = ".tapswoop-session.json"
    private const val LEGACY_MEDIA_DIR = ".recordly-media"
    const val NEW_MEDIA_DIR = ".tapswoop-media"

    fun migrateSettingsStore(context: Context) {
        migratePrefs(context, NEW_SETTINGS, LEGACY_SETTINGS, ::migrateSettingKey, ::migrateStoredValue)
        repairDoubleTapswoopKeys(context, NEW_SETTINGS)
    }

    fun migrateProjectPrefs(context: Context) {
        migratePrefs(context, NEW_PROJECTS, LEGACY_PROJECTS, { it }, ::migrateStoredValue)
    }

    fun migrateWebStorage(context: Context) {
        migratePrefs(context, NEW_WEB_STORAGE, LEGACY_WEB_STORAGE, ::migrateStorageKey, ::migrateStoredValue)
        repairDoubleTapswoopKeys(context, NEW_WEB_STORAGE)
    }

    fun migrateProjectFiles(root: File) {
        if (!root.isDirectory) return
        val files = root.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            val targetName = when {
                name.endsWith(LEGACY_BODY_SUFFIX) ->
                    name.removeSuffix(LEGACY_BODY_SUFFIX) + NEW_BODY_SUFFIX
                name.endsWith("$LEGACY_BODY_SUFFIX.bak") ->
                    name.removeSuffix("$LEGACY_BODY_SUFFIX.bak") + "$NEW_BODY_SUFFIX.bak"
                name.endsWith(".recordly") ->
                    name.removeSuffix(".recordly") + NEW_BODY_SUFFIX
                else -> null
            } ?: continue
            val target = File(root, targetName)
            try {
                if (target.exists()) {
                    // A previous interrupted migration left both; the new body
                    // is authoritative.
                    file.delete()
                } else if (!file.renameTo(target)) {
                    Log.w(TAG, "could not migrate project body ${file.name}")
                }
            } catch (error: Exception) {
                Log.w(TAG, "could not migrate project body ${file.name}", error)
            }
        }
        // The import scratch directory is not user data; rename when the new
        // location is absent, otherwise leave the old one for normal cleanup.
        val mediaRoot = root.parentFile
        if (mediaRoot != null) {
            val recordings = File(mediaRoot, "recordings")
            val legacyScratch = File(recordings, LEGACY_MEDIA_DIR)
            val newScratch = File(recordings, NEW_MEDIA_DIR)
            if (legacyScratch.isDirectory && !newScratch.exists()) {
                runCatching { legacyScratch.renameTo(newScratch) }
            }
        }
    }

    private fun migrateSettingKey(key: String): String = when {
        key == "recordly_custom_fonts" -> "tapswoop_custom_fonts"
        key.startsWith("recordly.tapswoop.onboarding.") ->
            "tapswoop.onboarding." + key.removePrefix("recordly.tapswoop.onboarding.")
        key.startsWith("recordly.tapswoop.") ->
            "tapswoop." + key.removePrefix("recordly.tapswoop.")
        key.startsWith("recordly_") -> "tapswoop_" + key.removePrefix("recordly_")
        key.startsWith("recordly.") -> "tapswoop." + key.removePrefix("recordly.")
        else -> key
    }

    /**
     * A previous build could have copied `recordly.tapswoop.*` keys with the
     * double prefix intact; collapse them once so the renderer sees the
     * canonical `tapswoop.*` keys.
     */
    private fun repairDoubleTapswoopKeys(context: Context, prefsName: String) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            var changed = false
            for ((key, value) in prefs.all) {
                if (!key.startsWith("tapswoop.tapswoop.")) continue
                val target = "tapswoop." + key.removePrefix("tapswoop.tapswoop.")
                if (!prefs.contains(target)) {
                    when (value) {
                        is String -> editor.putString(target, value)
                        is Boolean -> editor.putBoolean(target, value)
                        is Int -> editor.putInt(target, value)
                        is Long -> editor.putLong(target, value)
                        is Float -> editor.putFloat(target, value)
                        is Set<*> -> editor.putStringSet(target, value.filterIsInstance<String>().toSet())
                    }
                }
                editor.remove(key)
                changed = true
            }
            if (changed) editor.commit()
        } catch (error: Exception) {
            Log.w(TAG, "key repair failed for $prefsName", error)
        }
    }

    private fun migrateStorageKey(key: String): String = when {
        key == "recordly_custom_fonts" -> "tapswoop_custom_fonts"
        key.startsWith("recordly.tapswoop.onboarding.") ->
            "tapswoop.onboarding." + key.removePrefix("recordly.tapswoop.onboarding.")
        key.startsWith("recordly.tapswoop.") ->
            "tapswoop." + key.removePrefix("recordly.tapswoop.")
        key.startsWith("recordly.") -> "tapswoop." + key.removePrefix("recordly.")
        key.startsWith("recordly_") -> "tapswoop_" + key.removePrefix("recordly_")
        else -> key
    }

    private fun migrateStoredValue(value: String): String = value
        // Project paths inside folder metadata / export history / recents.
        .replace(LEGACY_BODY_SUFFIX, NEW_BODY_SUFFIX)
        .replace(LEGACY_SESSION_SUFFIX, NEW_SESSION_SUFFIX)

    private fun migratePrefs(
        context: Context,
        newName: String,
        legacyName: String,
        mapKey: (String) -> String,
        mapValue: (String) -> String,
    ) {
        try {
            val app = context.applicationContext
            val legacy = app.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
            val entries = legacy.all
            if (entries.isEmpty()) {
                // An earlier run may have cleared the values but left the XML.
                runCatching { File(app.dataDir, "shared_prefs/$legacyName.xml").delete() }
                return
            }
            val target = app.getSharedPreferences(newName, Context.MODE_PRIVATE)
            val editor = target.edit()
            for ((key, value) in entries) {
                val newKey = mapKey(key)
                if (target.contains(newKey)) continue
                when (value) {
                    is String -> editor.putString(newKey, mapValue(value))
                    is Boolean -> editor.putBoolean(newKey, value)
                    is Int -> editor.putInt(newKey, value)
                    is Long -> editor.putLong(newKey, value)
                    is Float -> editor.putFloat(newKey, value)
                    is Set<*> -> editor.putStringSet(newKey, value.filterIsInstance<String>().toSet())
                }
            }
            if (editor.commit()) {
                // Clear the legacy file only after the new one is durable.
                legacy.edit().clear().commit()
                runCatching {
                    File(app.dataDir, "shared_prefs/$legacyName.xml").delete()
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "prefs migration failed for $legacyName", error)
        }
    }
}
