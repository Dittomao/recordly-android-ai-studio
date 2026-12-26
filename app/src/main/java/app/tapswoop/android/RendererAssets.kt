package app.tapswoop.android

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Installs the built renderer from APK assets onto disk, with the JS bridge
 * already inlined into `index.html`.
 *
 * Two distinct reasons for the copy:
 *
 *   1. **Seeking.** An AssetManager stream is forward-only, so it cannot answer
 *      a Range request. Video scrubbing needs random access.
 *   2. **Inlining.** The bridge must exist before React mounts. Loading it as
 *      `<script src="/bridge-host/bridge.js">` makes boot depend on two more HTTP
 *      requests; if either fails, `window.electronAPI` is undefined and the
 *      renderer dies with "Cannot read properties of undefined". Inlining the
 *      source into the document removes the request, the 404, and the ordering
 *      question in one step.
 *
 * If the shell cannot be prepared, [install] throws. A loud failure at startup
 * beats a silent white-screen later.
 */
object RendererAssets {
    private const val TAG = "RendererAssets"
    private const val ASSET_ROOT = "renderer"
    private const val STAMP = ".installed"
    /**
     * Where `scripts/build-renderer.mjs` drops the two bridge sources.
     *
     * Deliberately not `__bridge`: AAPT drops asset entries whose names start
     * with an underscore, so that folder never ships and install fails on device
     * with "android.js is missing from the asset copy".
     */
    private const val BRIDGE_DIR = "bridge-host"
    private const val STAGING_PREFIX = "renderer.tmp-"
    private const val BACKUP_PREFIX = "renderer.old-"
    private val CLOSING_SCRIPT_TAG = Regex("</script", RegexOption.IGNORE_CASE)

    fun install(context: Context): File {
        val target = File(context.filesDir, "renderer")
        // A process kill between moving the old renderer aside and moving the
        // staged one into place leaves a complete `renderer.old-*` backup and
        // no target. Restore it before attempting a fresh install.
        restoreBackupIfMissing(context.filesDir, target)
        val stamp = File(target, STAMP)
        val wanted = installStamp(context)

        if (stamp.isFile && runCatching { stamp.readText().trim() }.getOrNull() == wanted) {
            cleanupStaleStaging(context.filesDir, deleteBackups = true)
            return target
        }

        Log.i(TAG, "installing renderer $wanted")
        cleanupStaleStaging(context.filesDir, deleteBackups = target.exists())
        val staging = File(context.filesDir, "$STAGING_PREFIX${System.nanoTime()}")
        staging.deleteRecursively()
        try {
            if (!staging.mkdirs() && !staging.isDirectory) {
                throw IOException("cannot create ${staging.path}")
            }

            copyTree(context.assets, ASSET_ROOT, staging)
            prepareShell(staging)
            verifyInstalledTree(staging)
            // Stamp only the staged, fully prepared tree; a failure before
            // the swap leaves any previous installation and its stamp intact.
            File(staging, STAMP).writeText(wanted)

            val backup = File(context.filesDir, "$BACKUP_PREFIX${System.nanoTime()}")
            if (target.exists()) {
                if (!target.renameTo(backup)) {
                    throw IOException("cannot move the previous renderer aside")
                }
            }
            if (!staging.renameTo(target)) {
                // Restore the previous renderer if the swap failed.
                if (backup.exists() && !backup.renameTo(target)) {
                    Log.e(TAG, "cannot restore previous renderer backup ${backup.name}")
                }
                throw IOException("cannot install the renderer at ${target.path}")
            }
            backup.deleteRecursively()
            Log.i(TAG, "renderer installed at ${target.path}")
            return target
        } catch (error: Throwable) {
            staging.deleteRecursively()
            throw error
        }
    }

    /** Restores the newest complete backup when an interrupted swap left no target. */
    private fun restoreBackupIfMissing(filesDir: File, target: File) {
        if (target.exists()) return
        val backups = filesDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(BACKUP_PREFIX) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        val newest = backups.firstOrNull() ?: return
        if (!newest.renameTo(target)) {
            Log.w(TAG, "cannot restore previous renderer backup ${newest.name}")
            return
        }
        Log.i(TAG, "restored previous renderer from ${newest.name}")
        backups.drop(1).forEach { runCatching { it.deleteRecursively() } }
    }

    /** Best-effort removal of staging/backup trees left by an interrupted install. */
    private fun cleanupStaleStaging(filesDir: File, deleteBackups: Boolean) {
        runCatching {
            filesDir.listFiles()?.forEach { entry ->
                if (entry.name.startsWith(STAGING_PREFIX) ||
                    (deleteBackups && entry.name.startsWith(BACKUP_PREFIX))
                ) {
                    entry.deleteRecursively()
                }
            }
        }
    }

    private fun verifyInstalledTree(root: File) {
        val index = File(root, "index.html")
        if (!index.isFile) {
            throw IOException("renderer/index.html is missing after the asset copy")
        }
        for (name in listOf("android.js", "bridge.js")) {
            if (!File(File(root, BRIDGE_DIR), name).isFile) {
                throw IOException("renderer/$BRIDGE_DIR/$name is missing from the asset copy")
            }
        }
    }

    /**
     * Identifies *this installation*, so a rebuild always reinstalls the
     * renderer.
     *
     * `lastUpdateTime` is part of the stamp on purpose: during development the
     * version name and code are unchanged between builds, and stamping only
     * those would keep serving yesterday's renderer after every rebuild — the
     * most confusing failure this class could have.
     */
    @Suppress("DEPRECATION")
    private fun installStamp(context: Context): String {
        val installed = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        return "${installed?.versionName.orEmpty()}@${installed?.lastUpdateTime ?: 0L}"
    }

    /**
     * Inlines `bridge-host/android.js` and `bridge-host/bridge.js` into index.html.
     *
     * Both are classic scripts placed in `<head>`, so they execute in document
     * order, before the deferred module script that mounts React. `android.js`
     * comes first because `bridge.js` snapshots `window.__tapswoopNative` while
     * it parses.
     */
    private fun prepareShell(root: File) {
        val index = File(root, "index.html")
        if (!index.isFile) {
            throw IOException("renderer/index.html is missing after the asset copy")
        }

        val html = index.readText()
        if (html.contains(BRIDGE_MARKER)) return

        val host = readBridgeFile(root, "android.js")
        val bridge = readBridgeFile(root, "bridge.js")

        val inline = buildString {
            append("<script>/* tapswoop-android-host */")
            append(escape(host))
            append("</script>\n")
            append("<script>").append(BRIDGE_MARKER)
            append(escape(bridge))
            append("</script>\n")
        }

        val headEnd = html.indexOf("</head>", ignoreCase = true)
        if (headEnd < 0) {
            throw IOException("renderer/index.html has no </head>; cannot inject the bridge")
        }

        val prepared = html.substring(0, headEnd) + inline + html.substring(headEnd)
        if (!prepared.contains(BRIDGE_MARKER)) {
            throw IOException("bridge injection produced no marker")
        }

        index.writeText(prepared)
        Log.i(TAG, "bridge inlined: ${host.length + bridge.length} bytes")
    }

    private fun readBridgeFile(root: File, name: String): String {
        val file = File(File(root, BRIDGE_DIR), name)
        if (!file.isFile) {
            throw IOException("renderer/$BRIDGE_DIR/$name is missing from the asset copy")
        }
        return file.readText()
    }

    /** A `</script` inside inlined source would close the element early. */
    private fun escape(source: String): String =
        source.replace(CLOSING_SCRIPT_TAG, "<\\/script")

    private fun copyTree(assets: AssetManager, assetPath: String, dir: File) {
        val children = try {
            assets.list(assetPath)
        } catch (error: IOException) {
            throw IOException("cannot list $assetPath", error)
        } ?: throw IOException("cannot list $assetPath")

        if (children.isEmpty()) {
            // AssetManager reports no children for a file (the built renderer
            // tree has no empty directories). A missing or unreadable asset is
            // fatal: silently skipping it would stamp a partial renderer as
            // installed and serve it until the next app update.
            try {
                assets.open(assetPath).use { input ->
                    dir.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (error: IOException) {
                throw IOException("cannot copy $assetPath", error)
            }
            return
        }

        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IOException("cannot create ${dir.path}")
        }
        for (child in children) {
            copyTree(assets, "$assetPath/$child", File(dir, child))
        }
    }
}
