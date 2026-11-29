package com.robin.carromai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.robin.carromai.MainActivity
import com.robin.carromai.R
import com.robin.carromai.overlay.BubblePanel
import com.robin.carromai.overlay.CarromBubble
import com.robin.carromai.overlay.OverlayStateOwner
import com.robin.carromai.overlay.OverlayWindow
import com.robin.carromai.permission.OverlayPermissions
import com.robin.carromai.ui.theme.CarromAITheme
import com.robin.carromai.vision.screen.MatchConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the assistant is doing right now. Owned by the service, observed by the UI. */
data class AssistantState(
    val running: Boolean = false,
    val message: AssistantMessage? = null,
)

/** Failures worth telling the user about. An enum so the UI can localize the text. */
enum class AssistantMessage {
    OVERLAY_PERMISSION_MISSING,
    START_REJECTED,
    FOREGROUND_START_FAILED,
    OVERLAY_ATTACH_FAILED,
}

/**
 * Keeps the bubble alive above the carrom game.
 *
 * Why a foreground service: a plain started service may be killed whenever the app is not visible,
 * which is exactly when the overlay is needed. A foreground service tells the system "this work is
 * user-visible and intentional", at the cost of a permanent, user-visible notification.
 *
 * `LifecycleService` is used so the ComposeView inside the overlay window gets a real
 * `LifecycleOwner`: Compose refuses to compose without one, and WindowManager windows have no
 * Activity to borrow it from.
 */
class OverlayService : LifecycleService() {

    private var overlayWindow: OverlayWindow? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Super first: LifecycleService moves its lifecycle to STARTED here, which the
        // composition added below depends on.
        super.onStartCommand(intent, flags, startId)

        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Stop requested from the notification")
            stopSelf()
            return START_NOT_STICKY
        }

        // Nothing below is allowed to run without a notification: the 5 s startForeground
        // deadline would otherwise kill us and look like a crash to the user.
        if (!promoteToForeground()) return START_NOT_STICKY

        // The panel's manual coin colours are the authoritative ownership answer, so they are loaded
        // as soon as the assistant is up (and survive the bubble being closed and reopened).
        MatchConfig.attach(this)

        if (!OverlayPermissions.canDrawOverlays(this)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW is not granted")
            fail(AssistantMessage.OVERLAY_PERMISSION_MISSING)
            return START_NOT_STICKY
        }

        if (!attachBubble()) {
            fail(AssistantMessage.OVERLAY_ATTACH_FAILED)
            return START_NOT_STICKY
        }

        _state.value = AssistantState(running = true)
        Log.i(TAG, "Assistant started")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Clean up before super.onDestroy(): LifecycleService destroys its lifecycle there, and
        // disposing a composition against a destroyed lifecycle can throw.
        overlayWindow?.remove()
        overlayWindow = null
        // Stated explicitly because the acceptance run could not tell which service had ended: the
        // assistant is its own service, so closing the bubble or stopping it never ends capture.
        Log.i(TAG, "Assistant stopped; the capture session is a separate service and stays running")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        // Keep any failure message: stopSelf() runs on the failure path too, and wiping the
        // reason here would hide it from the UI a frame after it appeared.
        _state.value = _state.value.copy(running = false)
        Log.i(TAG, "Assistant stopped")
        super.onDestroy()
    }

    private fun attachBubble(): Boolean {
        overlayWindow?.let { if (it.isAttached) return true }

        val window = overlayWindow ?: OverlayWindow(
            context = this,
            lifecycleOwner = this,
            savedStateRegistryOwner = OverlayStateOwner(),
        ).also { overlayWindow = it }

        return window.show(focusableWhen = BubblePanel.expanded) {
            CarromAITheme {
                CarromBubble()
            }
        }
    }

    private fun fail(message: AssistantMessage) {
        _state.value = AssistantState(running = false, message = message)
        stopSelf()
    }

    private fun promoteToForeground(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager == null) {
            Log.e(TAG, "NotificationManager is unavailable")
            fail(AssistantMessage.FOREGROUND_START_FAILED)
            return false
        }

        createNotificationChannel(manager)

        return try {
            startForeground(NOTIFICATION_ID, buildNotification())
            true
        } catch (e: RuntimeException) {
            // SecurityException / MissingForegroundServiceTypeException: the typed permission and
            // the manifest foregroundServiceType disagree, or the platform refused the promotion.
            Log.e(TAG, "startForeground was rejected", e)
            fail(AssistantMessage.FOREGROUND_START_FAILED)
            false
        }
    }

    private fun createNotificationChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_carrom)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(openApp)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notification_action_stop), stop)
            .build()
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val ACTION_START = "com.robin.carromai.action.START_ASSISTANT"
        private const val ACTION_STOP = "com.robin.carromai.action.STOP_ASSISTANT"
        private const val CHANNEL_ID = "carrom_assistant"
        private const val NOTIFICATION_ID = 1001

        private val _state = MutableStateFlow(AssistantState())

        /** Observable assistant state. Survives the Activity, resets with the process. */
        val state: StateFlow<AssistantState> = _state.asStateFlow()

        /**
         * Starts the assistant. Must be called from visible UI: since API 31 a foreground service
         * cannot be started from the background, and the call throws instead of silently failing.
         *
         * @return false when the system refused the start; [state] already carries the reason.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_START)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: RuntimeException) {
                // Covers ForegroundServiceStartNotAllowedException (API 31+, background start)
                // and SecurityException (a manifest permission is missing) without referencing a
                // class that older platforms do not have.
                Log.e(TAG, "The system refused to start the foreground service", e)
                _state.value = AssistantState(
                    running = false,
                    message = AssistantMessage.START_REJECTED,
                )
                false
            }
        }

        /** Stops the assistant and its notification. Triggers [onDestroy], which cleans up. */
        fun stop(context: Context): Boolean =
            context.stopService(Intent(context, OverlayService::class.java))
    }
}
