package com.gohar.store

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * The "download complete — tap to install" notification (v1.5.2).
 *
 * Posted by AppDownloader.finalizeCompletion() only when the store
 * is NOT in the foreground (GoharStoreApp.isAppForeground): while
 * the user is looking at the store, the list/detail screens already
 * show Install, and a notification on top would be noise.
 *
 * Two honest limits, both documented here and in the ship report:
 * - Android 13+ needs the POST_NOTIFICATIONS runtime permission
 *   for this notification to appear. The store has no runtime-
 *   permission flow (its only permission step is the unknown-sources
 *   Settings screen), so v1.5.2 does NOT request it: when it is not
 *   granted, areNotificationsEnabled() is false, no notification is
 *   posted, and reopening the store shows Install instead — that
 *   path always works. The download itself is unaffected either
 *   way: DownloadManager's own progress notification is posted by
 *   the system, not by the store.
 * - The tap fires the installer directly (ACTION_VIEW on the APK
 *   via FileProvider). If installs from unknown sources are not
 *   allowed yet, the system installer shows its own blocked screen
 *   with a Settings button; the store's Settings flow covers the
 *   same step from inside the app.
 */
object DownloadNotifications {

    const val CHANNEL_ID = "downloads"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    fun notifyComplete(
        context: Context,
        appId: String,
        displayName: String,
        apkFile: File,
    ) {
        if (GoharStoreApp.isAppForeground) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        ensureChannel(context)
        val uri = try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
        } catch (_: Exception) {
            return
        }
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            appId.hashCode(),
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.download_complete_title))
            .setContentText(
                context.getString(R.string.download_complete_tap_install, displayName),
            )
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context)
                .notify(appId.hashCode(), notification)
        } catch (_: Exception) {
            // No permission after all, or the channel vanished: the
            // reopen-the-store path still offers Install.
        }
    }
}
