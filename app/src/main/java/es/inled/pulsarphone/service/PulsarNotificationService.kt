package es.inled.pulsarphone.service

import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.LruCache
import es.inled.pulsarphone.PulsarPhoneApp
import es.inled.pulsarphone.data.NotificationPayload
import es.inled.pulsarphone.net.PulsarApiClient
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PulsarNotificationService : NotificationListenerService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val iconCache = LruCache<String, String>(64)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return

        val pkg = sbn.packageName ?: return
        // Do not forward our own notifications
        if (pkg == packageName) return

        if (!PulsarPhoneApp.instance.isConfigured()) return

        val notif = sbn.notification ?: return

        // 1. Filter out continuous / ongoing notifications (music players, background services, persistent tasks)
        if (sbn.isOngoing) return
        val flags = notif.flags
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_NO_CLEAR) != 0) return
        if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return

        // Exclude media playback and background service categories
        val category = notif.category
        if (category == Notification.CATEGORY_TRANSPORT ||
            category == Notification.CATEGORY_SERVICE ||
            category == Notification.CATEGORY_PROGRESS) {
            return
        }

        // Exclude media player notifications with active media sessions
        val extras = notif.extras
        if (extras != null) {
            if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
                extras.containsKey("android.mediaSession")) {
                return
            }
        }

        // 2. Filter out silent / silenced notifications (only bridge heads-up / alert / non-silent notifications)
        try {
            val ranking = Ranking()
            if (currentRanking?.getRanking(sbn.key, ranking) == true) {
                // IMPORTANCE_NONE(0), IMPORTANCE_MIN(1), IMPORTANCE_LOW(2) are silent
                if (ranking.importance < NotificationManager.IMPORTANCE_DEFAULT) {
                    return
                }
                if (ranking.isSuspended) return
                if (ranking.isAmbient) return
            } else {
                if (notif.priority < Notification.PRIORITY_DEFAULT) {
                    return
                }
            }
        } catch (e: Exception) {
            if (notif.priority < Notification.PRIORITY_DEFAULT) {
                return
            }
        }

        // Extract title and text
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = (extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: "").trim()

        // Filter group summaries without meaningful content
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0 && (title.isBlank() || text.isBlank())) {
            return
        }

        if (title.isBlank() && text.isBlank()) return

        val appName = try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            pkg
        }

        val appIconBase64 = getAppIconBase64(pkg)

        val payload = NotificationPayload(
            appName = appName,
            title = title,
            text = text,
            packageName = pkg,
            iconBase64 = appIconBase64
        )

        scope.launch {
            PulsarApiClient.sendNotification(payload)
        }
    }

    private fun getAppIconBase64(pkg: String): String? {
        iconCache.get(pkg)?.let { return it }

        return try {
            val drawable = packageManager.getApplicationIcon(pkg)
            val size = 96
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)

            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, stream)
            val base64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
            iconCache.put(pkg, base64)
            base64
        } catch (e: Exception) {
            null
        }
    }
}
