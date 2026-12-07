package com.gohar.store

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * DownloadManager completion receiver (v1.5.2). Manifest-registered
 * (see AndroidManifest.xml) so the system wakes the store for it
 * even when the app was swiped away or killed — that is the whole
 * point of background downloads.
 *
 * The work itself lives in AppDownloader.finalizeCompletion(): the
 * file is validated (size + APK magic, SHA-256 for the self-update),
 * the counter is recorded exactly once, and — when the store is not
 * in the foreground — the "tap to install" notification is posted.
 * All of it runs on a background thread via goAsync(), never on the
 * receiver's main thread: the self-update's SHA-256 alone hashes
 * ~17 MB.
 *
 * The receiver never launches the installer itself: Android 10+
 * blocks background activity launches, and an installer popping up
 * over whatever the user is doing would be the wrong UX anyway.
 * The notification is the way in.
 */
class DownloadCompleteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val dmId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
        if (dmId == -1L) return
        val pending = goAsync()
        Thread {
            try {
                AppDownloader.finalizeCompletion(context, dmId)
            } catch (_: Exception) {
                // A receiver must never crash the broadcast: the
                // worst case is a download the user re-taps to retry
                // (stateFor falls back to Install / Update), never a
                // dead receiver taking the completion with it.
            } finally {
                pending.finish()
            }
        }.start()
    }
}
