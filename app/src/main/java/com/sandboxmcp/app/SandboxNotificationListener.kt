package com.sandboxmcp.app

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.serialization.Serializable
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class NotificationItem(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val canReply: Boolean, val userId: Int
)

/**
 * Allows the MCP server to read active notifications and send background replies
 * without bringing any messaging app to the foreground.
 */
class SandboxNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = WeakReference(this)
        AppLogs.log("Accès aux notifications connecté")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instanceRef = null
        replyActions.clear()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val uid = extractUserId(sbn)
        val sandboxUid = AppConfig.getSandboxUserId(this)
        if (AppConfig.isIsolationEnabled(this) && sandboxUid > 0 && uid != sandboxUid) return
        val replyAction = findReplyAction(sbn.notification)
        if (replyAction != null) {
            replyActions[sbn.key] = replyAction
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) {
            replyActions.remove(sbn.key)
        }
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<SandboxNotificationListener>? = null
        private val replyActions = ConcurrentHashMap<String, Notification.Action>()

        val isConnected: Boolean
            get() = instanceRef?.get() != null

        fun listNotifications(): List<NotificationItem> {
            val svc = instanceRef?.get() ?: return emptyList()
            val active = try {
                svc.activeNotifications ?: emptyArray()
            } catch (_: Throwable) {
                emptyArray()
            }
            val isolated = AppConfig.isIsolationEnabled(svc)
            val sandboxUid = AppConfig.getSandboxUserId(svc)
            return active.mapNotNull { sbn ->
                val uid = extractUserId(sbn)
                if (isolated && sandboxUid > 0 && uid != sandboxUid) return@mapNotNull null
                val extras = sbn.notification?.extras ?: return@mapNotNull null
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                val replyAction = findReplyAction(sbn.notification)
                if (replyAction != null) {
                    replyActions[sbn.key] = replyAction
                }
                if (title.isBlank() && text.isBlank()) return@mapNotNull null
                NotificationItem(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    title = title,
                    text = text,
                    postTime = sbn.postTime,
                    canReply = replyAction != null,
                    userId = uid
                )
            }.sortedByDescending { it.postTime }
        }

        fun replyToNotification(key: String, replyText: String): Boolean {
            val svc = instanceRef?.get() ?: return false
            val targetSbn = svc.activeNotifications?.firstOrNull { it.key == key }
            val isolated = AppConfig.isIsolationEnabled(svc)
            val sandboxUid = AppConfig.getSandboxUserId(svc)
            if (isolated && sandboxUid > 0 && (targetSbn == null || extractUserId(targetSbn) != sandboxUid)) {
                replyActions.remove(key)
                return false
            }
            val action = replyActions[key]
                ?: targetSbn?.notification?.let { findReplyAction(it) }
                ?: return false

            val remoteInputs = action.remoteInputs ?: return false
            val primaryInput = remoteInputs.firstOrNull() ?: return false

            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(primaryInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(arrayOf(primaryInput), intent, bundle)

            return try {
                action.actionIntent.send(svc, 0, intent)
                AppLogs.log("Réponse notification envoyée ($key)")
                true
            } catch (t: Throwable) {
                AppLogs.log("Échec réponse notification: ${t.message}")
                false
            }
        }

        private fun extractUserId(sbn: StatusBarNotification): Int {
            val handle = sbn.user ?: return -1
            return try {
                val m = handle.javaClass.getMethod("getIdentifier")
                (m.invoke(handle) as? Int) ?: -1
            } catch (_: Throwable) {
                Regex("""UserHandle\{(-?\d+)\}""")
                    .find(handle.toString())
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?: handle.hashCode()
            }
        }

        private fun findReplyAction(notification: Notification?): Notification.Action? {
            val actions = notification?.actions ?: return null
            return actions.firstOrNull { action ->
                !action.remoteInputs.isNullOrEmpty() && action.actionIntent != null
            }
        }
    }
}
