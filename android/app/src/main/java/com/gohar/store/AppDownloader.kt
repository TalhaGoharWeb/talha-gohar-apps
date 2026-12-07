package com.gohar.store

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap

/** Download state for one app, persisted so it survives rotation
 * and process death. PAUSED is legacy only: the old custom
 * downloader could pause/resume a `.part` file, DownloadManager
 * cannot, so no NEW download ever enters PAUSED — a persisted
 * PAUSED from v1.5.1 or earlier just offers "Resume", which starts
 * a fresh DownloadManager download (see StoreActions.resumeDownload). */
enum class DownloadState {
    IDLE, DOWNLOADING, PAUSED, COMPLETE, FAILED
}

/**
 * APK downloads through the system DownloadManager (v1.5.2), replacing
 * the custom HttpURLConnection downloader (v1.4.0–v1.5.1).
 *
 * Why: the old downloader ran on a plain thread owned by the store
 * process — leaving the app (Home, switch apps, swipe away) killed
 * the process and the download with it. DownloadManager is a system
 * service: it keeps downloading while the store is backgrounded or
 * killed, retries on its own when the network drops, and needs no
 * new permission. Its own notification shows progress while the
 * download runs (VISIBILITY_VISIBLE); on completion the manifest
 * receiver (DownloadCompleteReceiver) validates the file, records
 * the counter exactly once, and posts the "tap to install"
 * notification when the store is not in the foreground.
 *
 * Where files live: DownloadManager can only write destinations the
 * system download service can reach, so APKs now go to the app's
 * external files dir (`getExternalFilesDir(DIRECTORY_DOWNLOADS)/`,
 * `<packageName>.apk`) instead of `cacheDir/downloads/`. FileProvider
 * already maps that dir (`external-files-path "downloads"` in
 * file_paths.xml), so installs work unchanged. A finished download
 * from the old location is moved over once, lazily, by isDownloaded()
 * — nobody re-downloads a 70 MB APK just because the folder moved.
 *
 * What survives in prefs ("downloads", same file as before):
 *   state_<id>  — DownloadState; url_<id>, vc_<id> — as before.
 *   dmid_<id>   — the DownloadManager id for this app's download
 *                 (-1 = none / a pre-DownloadManager download).
 *   dmowner_<dmId> — reverse lookup: which app id owns a DM id.
 *   size_<id>   — expected sizeBytes at enqueue (catalogue size).
 *   sha_<id>    — expected SHA-256, self-update only (the catalogue
 *                 carries no checksum for other apps).
 *   name_<id>   — display name at enqueue (for the completion
 *                 notification; the receiver has no catalogue).
 *   pkg_<id>    — packageName at enqueue (the receiver has no
 *                 StoreApp, so it builds the file path from this).
 *   counted_<id>_<vc> — exactly-once counter guard, set by
 *                 DownloadCounts.recordDownloadOnce before the POST.
 *
 * Pause/Resume are GONE for new downloads: DownloadManager has no
 * public pause API, and the old `.part` resume cannot transfer to
 * it. Cancel still works (removes the DM entry AND the file).
 */
object AppDownloader {

    private const val PREFS = "downloads"
    private const val RECONCILE_INTERVAL_MS = 1000L

    private val mainHandler = Handler(Looper.getMainLooper())

    /** In-memory progress (the source of truth while a download runs);
     * the persisted values lag behind by up to RECONCILE_INTERVAL_MS. */
    private val liveBytes = ConcurrentHashMap<String, Long>()
    private val liveTotal = ConcurrentHashMap<String, Long>()

    /** Last DM reconciliation per app id, so state()/progress() —
     * called from every row bind and the 2 s poll — do not hammer
     * the DownloadManager with a query on every call. */
    private val lastReconcileAt = ConcurrentHashMap<String, Long>()

    /** Listeners get the app id whose download changed (state or
     * progress). Called on the main thread. */
    private val listeners = mutableSetOf<(String) -> Unit>()

    @Synchronized
    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged(appId: String) {
        mainHandler.post {
            synchronized(listeners) { listeners.toList() }.forEach { it(appId) }
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun downloadManager(context: Context): DownloadManager =
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    /** The APK's home: the app's external files dir, where the system
     * DownloadManager can write. */
    fun downloadsDir(context: Context): File =
        (context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "Download"))
            .apply { if (!exists()) mkdirs() }

    fun apkFile(context: Context, app: StoreApp): File =
        File(downloadsDir(context), "${app.packageName}.apk")

    /** The same file, addressed without a StoreApp (the completion
     * receiver only has the persisted package name). */
    fun apkFileForPackage(context: Context, packageName: String): File =
        File(downloadsDir(context), "$packageName.apk")

    /** Old home (v1.4.0–v1.5.1): cacheDir/downloads/. Only read for
     * the one-time migration in isDownloaded(), and deleted by
     * start()/cancel/clear. */
    fun legacyApkFile(context: Context, app: StoreApp): File =
        File(File(context.cacheDir, "downloads"), "${app.packageName}.apk")

    /** Old resume fragment. DownloadManager cannot resume it, so it
     * is only ever deleted now, never written. */
    fun partFile(context: Context, app: StoreApp): File =
        legacyPartFile(context, app.packageName)

    /** The same fragment, addressed without a StoreApp (reconcile()
     * only has the app id and the persisted package name). */
    private fun legacyPartFile(context: Context, packageName: String): File =
        File(File(context.cacheDir, "downloads"), "$packageName.apk.part")

    fun state(context: Context, appId: String): DownloadState {
        reconcile(context.applicationContext, appId)
        val raw = prefs(context).getString("state_$appId", null) ?: return DownloadState.IDLE
        return try {
            DownloadState.valueOf(raw)
        } catch (_: IllegalArgumentException) {
            DownloadState.IDLE
        }
    }

    private fun setState(context: Context, appId: String, state: DownloadState) {
        prefs(context).edit().putString("state_$appId", state.name).apply()
    }

    private fun persistProgress(
        context: Context,
        appId: String,
        bytes: Long,
        total: Long,
    ) {
        prefs(context).edit()
            .putLong("bytes_$appId", bytes)
            .putLong("total_$appId", total)
            .apply()
    }

    /** One DownloadManager row: status + bytes, or null when the
     * entry is gone (removed by the user in the system Downloads UI,
     * or never enqueued). */
    private data class DmRow(val status: Int, val bytesSoFar: Long, val totalBytes: Long)

    private fun queryDm(context: Context, dmId: Long): DmRow? {
        if (dmId < 0) return null
        val cursor = try {
            downloadManager(context)
                .query(DownloadManager.Query().setFilterById(dmId))
        } catch (_: Exception) {
            return null
        } ?: return null
        cursor.use {
            if (!it.moveToFirst()) return null
            val status = it.getInt(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS),
            )
            val bytes = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
            )
            val total = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
            )
            return DmRow(status, bytes, total)
        }
    }

    /**
     * Reconcile a persisted DOWNLOADING state with the DownloadManager.
     * Silent by design — no listener notification: this runs from
     * state()/progress() inside row binds and the 2 s poll, and a
     * notify there would re-enter the refresh loop. The receiver's
     * finalizeCompletion() is the place that notifies. Throttled to
     * one query per app per second.
     */
    private fun reconcile(context: Context, appId: String) {
        val appContext = context.applicationContext
        if (prefs(appContext).getString("state_$appId", null) != DownloadState.DOWNLOADING.name) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - (lastReconcileAt[appId] ?: 0) < RECONCILE_INTERVAL_MS) return
        lastReconcileAt[appId] = now
        val dmId = prefs(appContext).getLong("dmid_$appId", -1)
        val row = queryDm(appContext, dmId)
        if (row == null) {
            // No DownloadManager entry: a pre-v1.5.2 download (its
            // thread died with the old process and can never finish),
            // or the user removed it in the system Downloads UI.
            // The legacy .part is useless to DownloadManager — drop
            // it so the next tap starts clean instead of resuming
            // into a file that can never complete.
            val packageName = prefs(appContext).getString("pkg_$appId", "") ?: ""
            if (packageName.isNotBlank()) {
                legacyPartFile(appContext, packageName).delete()
            }
            liveBytes.remove(appId)
            liveTotal.remove(appId)
            setState(appContext, appId, DownloadState.FAILED)
            return
        }
        when (row.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                liveBytes[appId] = row.bytesSoFar
                liveTotal[appId] = row.totalBytes
                persistProgress(appContext, appId, row.bytesSoFar, row.totalBytes)
                // Do NOT record the counter here: finalizeCompletion()
                // (receiver) owns that, exactly once. This only flips
                // the state so the UI can offer Install; the file
                // itself is validated by isDownloaded() at display
                // time and again by finalizeCompletion().
                setState(appContext, appId, DownloadState.COMPLETE)
            }
            DownloadManager.STATUS_FAILED -> {
                liveBytes.remove(appId)
                liveTotal.remove(appId)
                val packageName = prefs(appContext).getString("pkg_$appId", "") ?: ""
                if (packageName.isNotBlank()) {
                    apkFileForPackage(appContext, packageName).delete()
                }
                setState(appContext, appId, DownloadState.FAILED)
            }
            else -> {
                // RUNNING / PAUSED (waiting for network) / PENDING:
                // still downloading as far as the UI is concerned.
                liveBytes[appId] = row.bytesSoFar
                liveTotal[appId] = row.totalBytes
                persistProgress(appContext, appId, row.bytesSoFar, row.totalBytes)
            }
        }
    }

    /** 0..100, or -1 when the total is unknown (indeterminate). */
    fun progress(context: Context, appId: String): Int {
        reconcile(context.applicationContext, appId)
        val total = liveTotal[appId] ?: prefs(context).getLong("total_$appId", -1)
        val done = liveBytes[appId] ?: prefs(context).getLong("bytes_$appId", 0)
        if (total <= 0) return -1
        return ((done * 100) / total).toInt().coerceIn(0, 100)
    }

    fun isDownloading(context: Context, appId: String): Boolean =
        state(context, appId) == DownloadState.DOWNLOADING

    /** An APK is a plausible APK: exists, non-empty, the expected
     * size when one is known, and starts with the ZIP magic
     * (PK\x03\x04). The Dec 2026 trap — an HTML error page saved as
     * .apk — fails the magic check (and usually the size check too),
     * so it can never be offered for install. Side-effect free. */
    fun isValidApkFile(file: File, expectedSize: Long): Boolean {
        if (!file.exists() || file.length() <= 0) return false
        if (expectedSize > 0 && file.length() != expectedSize) return false
        return try {
            FileInputStream(file).use { input ->
                val magic = ByteArray(4)
                var read = 0
                while (read < 4) {
                    val n = input.read(magic, read, 4 - read)
                    if (n == -1) break
                    read += n
                }
                read == 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    /** One-time migration for a finished download from the old home
     * (cacheDir/downloads/, v1.5.1 and earlier): a valid legacy file
     * for the CURRENT versionCode is moved to the new home instead
     * of making the user re-download it. A stale or invalid legacy
     * file is left alone — isDownloaded() then returns false and the
     * next tap downloads fresh. */
    private fun maybeMigrateLegacy(context: Context, app: StoreApp) {
        val target = apkFile(context, app)
        if (target.exists()) return
        val legacy = legacyApkFile(context, app)
        if (!legacy.exists()) return
        val expectedSize = prefs(context).getLong("size_${app.id}", app.sizeBytes)
        if (!isValidApkFile(legacy, expectedSize)) return
        downloadsDir(context).mkdirs()
        if (!legacy.renameTo(target)) {
            // Different filesystems (internal cache vs emulated
            // external storage): copy instead of losing the file.
            try {
                legacy.copyTo(target, overwrite = true)
                legacy.delete()
            } catch (_: Exception) {
                target.delete()
                return
            }
        }
        partFile(context, app).delete()
    }

    /** A finished download is only "downloaded" when the final APK
     * file is actually there, is a real APK of the expected size,
     * AND is the current version. A COMPLETE download for an older
     * versionCode is stale, not downloaded (v1.4.6). Pure check
     * except for the one-time legacy migration above, which moves a
     * verified file and preserves every invariant here. */
    fun isDownloaded(context: Context, app: StoreApp): Boolean {
        if (state(context, app.id) != DownloadState.COMPLETE) return false
        if (prefs(context).getLong("vc_${app.id}", -1) != app.versionCode) return false
        maybeMigrateLegacy(context, app)
        val expectedSize = prefs(context).getLong("size_${app.id}", app.sizeBytes)
        return isValidApkFile(apkFile(context, app), expectedSize)
    }

    /**
     * Start a download with the system DownloadManager. Every start
     * is a fresh enqueue: DownloadManager resumes across process
     * death and network drops on its own, and it cannot resume the
     * old `.part` file, so [resume] is accepted for source
     * compatibility and ignored. A start while the reconciled state
     * is DOWNLOADING is a no-op (no second entry for the same app).
     * [expectedSha256] is the store self-update's checksum; catalogue
     * apps have none, so it stays null for them.
     */
    fun start(
        context: Context,
        app: StoreApp,
        resume: Boolean,
        expectedSha256: String? = null,
    ) {
        val appContext = context.applicationContext
        val url = app.downloadUrl()
        if (url.isNullOrBlank()) {
            ToastHelper.show(
                appContext, ToastHelper.Type.ERROR,
                appContext.getString(R.string.no_download_link, app.name),
            )
            return
        }
        if (state(appContext, app.id) == DownloadState.DOWNLOADING) return

        // Fresh start: a stale final APK / legacy .part for this app
        // is useless to DownloadManager — drop them so the new
        // download cannot be confused with an old file.
        partFile(appContext, app).delete()
        apkFile(appContext, app).delete()
        legacyApkFile(appContext, app).delete()
        liveBytes.remove(app.id)
        liveTotal.remove(app.id)
        persistProgress(appContext, app.id, 0, -1)
        prefs(appContext).edit()
            .putString("url_${app.id}", url)
            .putLong("vc_${app.id}", app.versionCode)
            .putLong("size_${app.id}", app.sizeBytes)
            .putString("sha_${app.id}", expectedSha256 ?: "")
            .putString("name_${app.id}", app.displayName())
            .putString("pkg_${app.id}", app.packageName)
            .putLong("dmid_${app.id}", -1)
            .apply()

        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(app.displayName())
            .setDescription("v${app.versionName}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(
                appContext,
                Environment.DIRECTORY_DOWNLOADS,
                "${app.packageName}.apk",
            )
            .setMimeType("application/vnd.android.package-archive")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
        val dmId = try {
            downloadManager(appContext).enqueue(request)
        } catch (_: Exception) {
            // e.g. external storage unavailable: the download cannot
            // start. FAILED surfaces as a retry (Install / Update),
            // never a crash and never a stuck "Downloading".
            setState(appContext, app.id, DownloadState.FAILED)
            notifyChanged(app.id)
            return
        }
        prefs(appContext).edit()
            .putLong("dmid_${app.id}", dmId)
            .putString("dmowner_$dmId", app.id)
            .apply()
        setState(appContext, app.id, DownloadState.DOWNLOADING)
        notifyChanged(app.id)
    }

    /**
     * The completion path — called ONLY by DownloadCompleteReceiver,
     * on a background thread (the receiver uses goAsync). This is
     * the single place a finished download is validated, counted,
     * and announced, foreground and background alike, so the counter
     * can never double-fire and a bad file can never become an
     * install. Unknown DM ids (not ours) are ignored: the receiver
     * gets every DownloadManager completion on the device.
     */
    fun finalizeCompletion(context: Context, dmId: Long) {
        val appContext = context.applicationContext
        val appId = prefs(appContext).getString("dmowner_$dmId", null) ?: return
        val row = queryDm(appContext, dmId)
        if (row == null) {
            // Entry gone (removed in the system Downloads UI): if we
            // thought it was downloading, it failed.
            if (prefs(appContext).getString("state_$appId", null) ==
                DownloadState.DOWNLOADING.name
            ) {
                setState(appContext, appId, DownloadState.FAILED)
                notifyChanged(appId)
            }
            return
        }
        when (row.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                val packageName = prefs(appContext).getString("pkg_$appId", "") ?: ""
                val file = apkFileForPackage(appContext, packageName)
                val expectedSize = prefs(appContext).getLong("size_$appId", -1)
                val expectedSha = prefs(appContext).getString("sha_$appId", "") ?: ""
                val valid = packageName.isNotBlank() &&
                    isValidApkFile(file, expectedSize) &&
                    (expectedSha.isBlank() || shaMatches(file, expectedSha))
                if (!valid) {
                    // Bad file (truncated, wrong size, HTML error
                    // page, SHA mismatch for the self-update): delete
                    // it so it can never be offered for install, and
                    // fail so the next tap downloads fresh. No count,
                    // no notification.
                    file.delete()
                    liveBytes.remove(appId)
                    liveTotal.remove(appId)
                    setState(appContext, appId, DownloadState.FAILED)
                    notifyChanged(appId)
                    return
                }
                liveBytes.remove(appId)
                liveTotal.remove(appId)
                persistProgress(appContext, appId, file.length(), file.length())
                setState(appContext, appId, DownloadState.COMPLETE)
                // Exactly once, even if this broadcast is delivered
                // twice or the app also observes COMPLETE: the flag
                // is committed before the POST fires.
                val versionCode = prefs(appContext).getLong("vc_$appId", -1)
                DownloadCounts.recordDownloadOnce(appContext, appId, versionCode)
                notifyChanged(appId)
                val displayName = prefs(appContext).getString("name_$appId", null)
                    ?: appId
                DownloadNotifications.notifyComplete(appContext, appId, displayName, file)
            }
            DownloadManager.STATUS_FAILED -> {
                val packageName = prefs(appContext).getString("pkg_$appId", "") ?: ""
                if (packageName.isNotBlank()) {
                    apkFileForPackage(appContext, packageName).delete()
                }
                liveBytes.remove(appId)
                liveTotal.remove(appId)
                setState(appContext, appId, DownloadState.FAILED)
                notifyChanged(appId)
            }
            else -> {
                // Still running / pending: nothing to finalize.
            }
        }
    }

    /** SHA-256 of [file] as lowercase hex, or null on any error. */
    fun sha256Hex(file: File): String? = SelfUpdate.sha256Hex(file)

    private fun shaMatches(file: File, expectedSha256: String): Boolean {
        if (!file.exists()) return false
        val actual = sha256Hex(file) ?: return false
        return actual.equals(expectedSha256.trim().lowercase(), ignoreCase = true)
    }

    /** Cancel: remove the DownloadManager entry (which also removes
     * its system notification and partial file) AND delete every
     * local file for this app, so nothing lingers. A download that
     * already finished is cancelled the same way — the DM entry is
     * removed and the APK deleted. */
    fun cancelForApp(context: Context, app: StoreApp) {
        val appContext = context.applicationContext
        val dmId = prefs(appContext).getLong("dmid_${app.id}", -1)
        if (dmId != -1L) {
            try {
                downloadManager(appContext).remove(dmId)
            } catch (_: Exception) {
            }
            prefs(appContext).edit()
                .remove("dmowner_$dmId")
                .remove("dmid_${app.id}")
                .apply()
        }
        partFile(appContext, app).delete()
        apkFile(appContext, app).delete()
        legacyApkFile(appContext, app).delete()
        liveBytes.remove(app.id)
        liveTotal.remove(app.id)
        persistProgress(appContext, app.id, 0, -1)
        setState(appContext, app.id, DownloadState.IDLE)
        notifyChanged(app.id)
    }

    /**
     * After a successful install the download state is done: clear it
     * (and the APK file) so the row goes back to Open. Called lazily
     * from StoreActions.stateFor when the installed version is current.
     */
    fun resetAfterInstall(context: Context, app: StoreApp) {
        if (state(context, app.id) != DownloadState.COMPLETE) return
        apkFile(context, app).delete()
        liveBytes.remove(app.id)
        liveTotal.remove(app.id)
        setState(context.applicationContext, app.id, DownloadState.IDLE)
        notifyChanged(app.id)
    }

    /** Forget everything about one app's download (fresh start).
     * Also removes its DownloadManager entry, so a download in
     * flight does not keep running after its state was cleared. */
    fun clear(context: Context, appId: String) {
        val appContext = context.applicationContext
        val dmId = prefs(appContext).getLong("dmid_$appId", -1)
        if (dmId != -1L) {
            try {
                downloadManager(appContext).remove(dmId)
            } catch (_: Exception) {
            }
        }
        liveBytes.remove(appId)
        liveTotal.remove(appId)
        prefs(appContext).edit()
            .remove("state_$appId")
            .remove("bytes_$appId")
            .remove("total_$appId")
            .remove("url_$appId")
            .remove("vc_$appId")
            .remove("dmid_$appId")
            .remove("size_$appId")
            .remove("sha_$appId")
            .remove("name_$appId")
            .remove("pkg_$appId")
            .remove("dmowner_$dmId")
            .apply()
    }

    /** Files currently sitting in the downloads dirs (new home +
     * legacy home). */
    fun cachedDownloadFiles(context: Context): List<File> {
        val files = mutableListOf<File>()
        downloadsDir(context).listFiles()?.filter { it.isFile }?.let { files += it }
        File(context.cacheDir, "downloads").listFiles()
            ?.filter { it.isFile }?.let { files += it }
        return files
    }

    /**
     * Clear every cached download — the Settings screen's "Clear
     * downloaded files". Removes every DownloadManager entry the
     * store knows, deletes ALL .apk/.part files in both downloads
     * dirs, AND every per-app download key (state_/bytes_/total_/
     * url_/vc_/dmid_/size_/sha_/name_/pkg_/dmowner_) in the
     * "downloads" prefs, so no app is left in a state that offers a
     * stale file for install. Returns the bytes freed.
     *
     * Why the prefs matter, not just the files: stateFor() offers
     * READY_TO_INSTALL whenever the persisted state is COMPLETE and
     * the saved vc equals the current versionCode — the file check in
     * isDownloaded() only asks that the file exists and is non-empty.
     * A same-version bad file (Dec 2026: Drive's HTML warning page
     * saved as the .apk) therefore passes both checks, and tapping
     * Install would install it again. Clearing the state keys makes
     * state() return IDLE, so isDownloaded() is false and stateFor()
     * falls through to NOT_INSTALLED (or UPDATE_AVAILABLE when an
     * older build is installed) — and the next tap on Install runs
     * AppDownloader.start() fresh from the catalogue URL.
     *
     * A download in flight is removed from DownloadManager first
     * (its system notification goes away with it); the files are
     * deleted here too, so nothing lingers either way.
     */
    fun clearAllDownloads(context: Context): Long {
        val appContext = context.applicationContext
        val dm = try {
            downloadManager(appContext)
        } catch (_: Exception) {
            null
        }
        liveBytes.clear()
        liveTotal.clear()
        var freed = 0L
        cachedDownloadFiles(appContext).forEach { file ->
            freed += file.length()
            file.delete()
        }
        val editor = prefs(appContext).edit()
        prefs(appContext).all.keys.forEach { key ->
            val isDownloadKey = key.startsWith("state_") ||
                key.startsWith("bytes_") ||
                key.startsWith("total_") ||
                key.startsWith("url_") ||
                key.startsWith("vc_") ||
                key.startsWith("dmid_") ||
                key.startsWith("size_") ||
                key.startsWith("sha_") ||
                key.startsWith("name_") ||
                key.startsWith("pkg_") ||
                key.startsWith("dmowner_") ||
                key.startsWith("counted_")
            if (!isDownloadKey) return@forEach
            if (key.startsWith("dmid_")) {
                val dmId = prefs(appContext).getLong(key, -1)
                if (dmId != -1L) {
                    try {
                        dm?.remove(dmId)
                    } catch (_: Exception) {
                    }
                }
            }
            editor.remove(key)
        }
        editor.apply()
        return freed
    }
}
