package ai.openclaw.wear

import ai.openclaw.wear.shared.wearSha256Hex
import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID

internal class WearReplyNotifier(
  private val context: Context,
) {
  fun show(inbound: WearInboundEvent) {
    val event = parseWearChatEvent(inbound.payload) ?: return
    if (event.state != "final") return
    val message = event.message ?: return
    if (message.role != "assistant") return
    val sessionKey = event.sessionKey ?: return
    val fallbackIdentity =
      event.runId
        ?: listOf(
          "source:${inbound.sourceNodeId}",
          "stream:${inbound.streamId ?: "legacy"}",
          "sequence:${inbound.sequence}",
        ).joinToString("\u0000")
    val notificationTag =
      replyNotificationTag(sessionKey, message, fallbackIdentity, "${inbound.sourceNodeId}\u0000${event.gatewayRoute.orEmpty()}")
    notify(notificationTag) {
      val replyAction = createReplyAction(sessionKey, notificationTag, inbound.sourceNodeId, event.gatewayRoute)
      val agent = Person.Builder().setName("OpenClaw").build()
      replyNotification(context.getString(R.string.notification_title), message.text)
        .setOnlyAlertOnce(true)
        .setStyle(
          NotificationCompat
            .MessagingStyle(agent)
            .addMessage(message.text, message.timestamp ?: System.currentTimeMillis(), agent),
        ).addAction(replyAction)
        .build()
    }
  }

  fun showReplyFailure(
    sessionKey: String,
    notificationTag: String,
    phoneNodeId: String,
    gatewayRoute: String?,
    reply: String,
    inputId: String,
  ) {
    notify(notificationTag) {
      replyNotification(
        context.getString(R.string.notification_reply_failed_title),
        context.getString(R.string.notification_reply_failed_text),
      ).addAction(createReplyAction(sessionKey, notificationTag, phoneNodeId, gatewayRoute, reply, inputId))
        .addAction(createReplyAction(sessionKey, notificationTag, phoneNodeId, gatewayRoute, inputId = "wear-notification-${UUID.randomUUID()}"))
        .build()
    }
  }

  fun showPreferredPhoneChanged(notificationTag: String) {
    notify(notificationTag) {
      replyNotification(
        context.getString(R.string.notification_phone_changed_title),
        context.getString(R.string.notification_phone_changed_text),
      ).build()
    }
  }

  private fun replyNotification(
    title: String,
    text: String,
  ): NotificationCompat.Builder =
    NotificationCompat
      .Builder(context, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(title)
      .setContentText(text)
      .setContentIntent(
        PendingIntent.getActivity(
          context,
          NOTIFICATION_ID,
          Intent(context, MainActivity::class.java),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ),
      ).setAutoCancel(true)
      .setLocalOnly(true)

  private fun createReplyAction(
    sessionKey: String,
    notificationTag: String,
    phoneNodeId: String,
    gatewayRoute: String?,
    failedReply: String? = null,
    inputId: String? = null,
  ): NotificationCompat.Action {
    val isRetry = failedReply != null
    val replyIntent =
      Intent(context, WearReplyReceiver::class.java).apply {
        action = replyPendingIntentAction(sessionKey, notificationTag) + if (isRetry) ".retry" else ""
        putExtra(EXTRA_SESSION_KEY, sessionKey)
        putExtra(EXTRA_NOTIFICATION_TAG, notificationTag)
        putExtra(EXTRA_PHONE_NODE_ID, phoneNodeId)
        putExtra(EXTRA_GATEWAY_ROUTE, gatewayRoute)
        inputId?.let { putExtra(EXTRA_INPUT_ID, it) }
        // RemoteInput choices truncate long text; the retry carries the original.
        failedReply?.let { putExtra(REPLY_RESULT_KEY, it) }
      }
    val replyPendingIntent =
      PendingIntent.getBroadcast(
        context,
        NOTIFICATION_ID,
        replyIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or
          (if (isRetry) PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_MUTABLE),
      )
    return NotificationCompat.Action
      .Builder(
        R.drawable.ic_notification,
        context.getString(if (isRetry) R.string.recovery_send_again else R.string.notification_reply),
        replyPendingIntent,
      ).apply {
        if (!isRetry) {
          addRemoteInput(
            RemoteInput
              .Builder(REPLY_RESULT_KEY)
              .setLabel(context.getString(R.string.notification_reply))
              .build(),
          )
        }
      }.setAllowGeneratedReplies(!isRetry)
      .build()
  }

  private fun notificationsAllowed(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

  @SuppressLint("MissingPermission")
  private inline fun notify(
    notificationTag: String,
    build: () -> android.app.Notification,
  ) {
    if (!notificationsAllowed()) return
    val manager = context.getSystemService(NotificationManager::class.java)
    if (manager.getNotificationChannel(CHANNEL_ID) == null) {
      manager.createNotificationChannel(
        NotificationChannel(
          CHANNEL_ID,
          context.getString(R.string.notification_channel_name),
          NotificationManager.IMPORTANCE_DEFAULT,
        ),
      )
    }
    val notification = build()
    if (!notificationsAllowed()) return
    try {
      NotificationManagerCompat.from(context).notify(notificationTag, NOTIFICATION_ID, notification)
    } catch (_: SecurityException) {
      // Permission can be revoked between the explicit check and notify().
    }
  }

  private companion object {
    const val CHANNEL_ID = "openclaw_wear_replies"
  }
}

class WearReplyReceiver : BroadcastReceiver() {
  override fun onReceive(
    context: Context,
    intent: Intent,
  ) {
    val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.takeIf { it.isNotBlank() } ?: return
    val notificationTag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG)?.takeIf { it.isNotBlank() } ?: return
    val phoneNodeId = intent.getStringExtra(EXTRA_PHONE_NODE_ID)?.takeIf { it.isNotBlank() } ?: return
    val gatewayRoute = intent.getStringExtra(EXTRA_GATEWAY_ROUTE)
    val typedReply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY_RESULT_KEY)
    val reply =
      (typedReply ?: intent.getStringExtra(REPLY_RESULT_KEY))
        ?.toString()
        ?.trim()
        ?.takeIf { it.isNotEmpty() } ?: return
    val pendingResult = goAsync()
    val app =
      context.applicationContext as? WearApplication
        ?: run {
          pendingResult.finish()
          return
        }
    app.processScope.launch {
      var inputId = intent.getStringExtra(EXTRA_INPUT_ID) ?: notificationReplyIdempotencyKey(sessionKey, notificationTag, reply)
      try {
        // Broadcast receivers have a short execution window. Bound discovery,
        // transport, and response wait together so finish() always wins the race.
        withTimeout(REPLY_BROADCAST_TIMEOUT_MS) {
          val attempt =
            WearSendAttempt(
              sessionKey = sessionKey,
              message = reply,
              idempotencyKey = inputId,
              phoneNodeId = phoneNodeId,
              gatewayRoute = gatewayRoute,
            )
          try {
            app.gatewayRepository.send(attempt)
          } catch (err: WearProxyException) {
            if (typedReply != null || !err.cancelledInput) throw err
            // A replay of this same Send again action must select the same replacement.
            inputId = "wear-notification-${wearSha256Hex(inputId)}"
            // A legacy notification follows the phone's focus on each tap. It cannot pin two sends to the same Gateway.
            if (gatewayRoute == null) throw err
            app.gatewayRepository.send(attempt.copy(idempotencyKey = inputId))
          }
        }
        NotificationManagerCompat.from(context).cancel(notificationTag, NOTIFICATION_ID)
      } catch (err: Throwable) {
        if (err is CancellationException && err !is TimeoutCancellationException) throw err
        val message = if (err is TimeoutCancellationException) "Wear notification reply timed out" else "Wear notification reply failed"
        Log.w(LOG_TAG, message, err)
        val notifier = WearReplyNotifier(context.applicationContext)
        when (notificationReplyFailureAction(err)) {
          NotificationReplyFailureAction.RetrySamePhone -> notifier.showReplyFailure(sessionKey, notificationTag, phoneNodeId, gatewayRoute, reply, inputId)
          NotificationReplyFailureAction.OpenApp -> notifier.showPreferredPhoneChanged(notificationTag)
        }
      } finally {
        pendingResult.finish()
      }
    }
  }
}

private const val EXTRA_INPUT_ID = "openclaw_wear_input_id"
internal const val EXTRA_SESSION_KEY = "openclaw_wear_session_key"
internal const val EXTRA_NOTIFICATION_TAG = "openclaw_wear_notification_tag"
internal const val EXTRA_PHONE_NODE_ID = "openclaw_wear_phone_node_id"
internal const val EXTRA_GATEWAY_ROUTE = "openclaw_wear_gateway_route"

internal fun replyNotificationTag(
  sessionKey: String,
  message: WearChatMessage,
  fallbackIdentity: String,
  origin: String = "",
): String {
  val messageIdentity =
    when {
      message.id != null -> "id:${message.id}"
      message.timestamp != null -> "timestamp:${message.timestamp}\u0000${message.role}\u0000${message.text}"
      else -> "fallback:$fallbackIdentity"
    }
  return "ai.openclaw.wear.NOTIFICATION.${wearSha256Hex("$origin\u0000$sessionKey\u0000$messageIdentity")}"
}

internal fun replyPendingIntentAction(
  sessionKey: String,
  notificationTag: String,
): String = "ai.openclaw.wear.REPLY.${wearSha256Hex("$sessionKey\u0000$notificationTag")}"

internal fun notificationReplyIdempotencyKey(
  sessionKey: String,
  notificationTag: String,
  reply: String,
): String = "wear-notification-${wearSha256Hex("$sessionKey\u0000$notificationTag\u0000$reply")}"

internal enum class NotificationReplyFailureAction {
  RetrySamePhone,
  OpenApp,
}

internal fun notificationReplyFailureAction(error: Throwable): NotificationReplyFailureAction =
  if (error is WearProxyException && error.code == "phone_changed") {
    NotificationReplyFailureAction.OpenApp
  } else {
    NotificationReplyFailureAction.RetrySamePhone
  }

private const val LOG_TAG = "OpenClawWear"
private const val NOTIFICATION_ID = 7301
private const val REPLY_BROADCAST_TIMEOUT_MS = 5_000L
