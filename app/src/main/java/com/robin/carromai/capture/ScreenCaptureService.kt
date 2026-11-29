package com.robin.carromai.capture

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.robin.carromai.MainActivity
import com.robin.carromai.R
import com.robin.carromai.vision.AnalysisRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Keeps a MediaProjection capture session alive while the user plays carrom in another app.
 *
 * This is intentionally a **separate** foreground service from `OverlayService`:
 *
 * - The bubble must be usable with no capture consent at all. Giving the overlay service a
 *   `mediaProjection` type would make it claim to be projecting every time it runs, and Android
 *   14+ refuses to start a `mediaProjection` foreground service without a live consent - which
 *   would break Milestone 1 immediately.
 * - Capture can end at any moment (status-bar chip, screen lock) while the bubble must survive.
 *
 * The startup order is forced by the platform and must not be rearranged:
 *
 *   1. the Activity collects the user's consent Intent,
 *   2. this service is started with that consent as extras,
 *   3. `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` - the promise,
 *   4. `getMediaProjection(resultCode, data)` - redeeming the consent,
 *   5. register the callback, then `createVirtualDisplay()` once.
 *
 * Doing 4 before 3 throws `SecurityException` on Android 14+ and kills the process.
 *
 * A plain [Service] is enough here: unlike the overlay there is no Compose content to host, so
 * there is no `LifecycleOwner` to provide.
 */
class ScreenCaptureService : Service() {

    private var session: CaptureSession? = null

    /** Scope for the preview-visibility observer; cancelled in [onDestroy]. */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var visibilityJob: Job? = null

    /** Token of this session in [CapturePreview]; 0 while no capture session is being started. */
    private var previewSession = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Preview conversion follows the app screen's visibility and nothing else. Only the
        // FrameReader gate is flipped here, so a hidden app keeps capturing and just stops
        // converting - capture never depends on this collector.
        visibilityJob = serviceScope.launch {
            CapturePreview.uiVisible.collect { visible -> session?.setPreviewActive(visible) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        try {
            handleStart(intent)
        } catch (e: RuntimeException) {
            // Nothing that happens while starting capture may crash the app that hosts it: report
            // the failure, release whatever exists, and let the user retry from the UI.
            Log.e(TAG, "Unexpected failure while starting capture", e)
            fail(CaptureMessage.PROJECTION_FAILED)
            START_NOT_STICKY
        }

    private fun handleStart(intent: Intent?): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Stop requested from the capture notification")
            stopCapture()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        // The consent Intent is single-use: it is read here, used once below, and never stored.
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            // A restart after the process died arrives with a null intent and therefore no
            // consent. Capturing without consent is both impossible and wrong, so stop here.
            Log.w(TAG, "Start without projection consent; not capturing")
            fail(CaptureMessage.PROJECTION_FAILED)
            return START_NOT_STICKY
        }

        // A normal permission, granted at install from the manifest. Logged so a refusal can be
        // told apart from a missing projection grant without guessing from the stack trace.
        Log.i(
            TAG,
            "Consent granted; FOREGROUND_SERVICE_MEDIA_PROJECTION granted=" +
                (checkSelfPermission(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION) ==
                    PackageManager.PERMISSION_GRANTED),
        )

        // 3. The typed foreground service must be running before the token is redeemed.
        if (!promoteToForeground()) return START_NOT_STICKY

        // 4 + 5.
        if (!startCapture(resultCode, resultData)) {
            fail(CaptureMessage.PROJECTION_FAILED)
            return START_NOT_STICKY
        }

        _state.value = CaptureState(capturing = true)
        Log.i(TAG, "Screen capture started")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Reached after an explicit stop (both paths already tore the session down) and also when
        // the system kills the service. Teardown is idempotent, so calling it again is safe.
        Log.i(TAG, "Capture service destroyed (session=${session != null}): explicit stop or system kill")
        session?.stopByApp()
        session = null
        // The preview dies with the session that produced it, before the service is gone.
        endPreviewSession()
        stopAnalysis()
        visibilityJob?.cancel()
        visibilityJob = null
        serviceScope.cancel()
        removeForegroundNotification()
        // Keep any message (for example STOPPED_BY_SYSTEM) so the UI can still explain itself.
        _state.value = _state.value.copy(capturing = false)
        Log.i(TAG, "Capture service stopped")
        super.onDestroy()
    }

    private fun promoteToForeground(): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager == null) {
            Log.e(TAG, "NotificationManager is unavailable")
            fail(CaptureMessage.FOREGROUND_START_FAILED)
            return false
        }

        createNotificationChannel(manager)

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // The 3-arg overload exists from API 29. It is used instead of the typed
                // ServiceCompat helper because this project pins an older androidx.core.
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                // API 26-28: foreground service types are not enforced.
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            true
        } catch (e: RuntimeException) {
            // SecurityException (no live consent / wrong type) or
            // MissingForegroundServiceTypeException (manifest and call disagree).
            Log.e(TAG, "startForeground with the mediaProjection type was rejected", e)
            fail(CaptureMessage.FOREGROUND_START_FAILED)
            false
        }
    }

    private fun startCapture(resultCode: Int, resultData: Intent): Boolean {
        // Only one projection may be active per app: end any previous session first.
        session?.stopByApp()
        session = null
        endPreviewSession()
        stopAnalysis()

        // Resolve the display size before redeeming the consent: the consent Intent is
        // single-use, so a failure here must not consume it.
        val (width, height, densityDpi) = captureSize() ?: run {
            Log.e(TAG, "Unable to determine the size of the default display")
            return false
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            Log.e(TAG, "MediaProjectionManager is unavailable")
            return false
        }

        val projection = try {
            // 4. Redeeming the consent. Only legal now that the typed FGS is running.
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: RuntimeException) {
            Log.e(TAG, "getMediaProjection was refused", e)
            return false
        }

        if (projection == null) {
            Log.e(TAG, "getMediaProjection returned null")
            return false
        }

        val token = startPreviewSession()

        // Capture owns analysis (F1): the vision session starts here, with the capture session it
        // serves, and ends when that capture ends. It is started - and its tap attached to the
        // engine it belongs to - before the session that delivers frames is built, so a failure to
        // start analysis can never leave a half-wired session behind. A null tap means analysis
        // could not start; capture then simply runs without it.
        val tap = AnalysisRuntime.startCapture(width, height)
        if (tap != null) {
            Log.i(TAG, "Frame tap attached at ${width}x$height, feeding the raw analysis drain")
        }

        val newSession = CaptureSession(
            onSystemStopped = ::onProjectionStoppedBySystem,
            onContentResized = { width, height ->
                Log.i(TAG, "Captured content resized to ${width}x$height")
                // Phase 5: the new geometry is live, so the tap retires the frame queued for the
                // old one and resets its gate. The pool retires old-generation leases on the next
                // acquire at the new size; the engine reallocates its destination the same way.
                // The engine and its binding are untouched, so a rotation never disconnects analysis.
                AnalysisRuntime.resizeCapture(width, height)
            },
            onSwapFailed = { fail(CaptureMessage.PROJECTION_FAILED) },
            // Runs on the capture thread: it only offers the frame to the store, which decides
            // there (by token and by visibility) whether it is worth keeping.
            onPreview = { bitmap, info -> CapturePreview.publish(token, bitmap, info) },
            frameTap = tap,
        )
        session = newSession

        // 5. Register callback + create the virtual display, once.
        if (!newSession.start(projection, width, height, densityDpi)) {
            session = null
            endPreviewSession()
            stopAnalysis()
            return false
        }

        // A session that starts while the screen is already visible must begin converting now,
        // not on the next visibility change.
        newSession.setPreviewActive(CapturePreview.uiVisible.value)

        return true
    }

    /**
     * The system ended the session (status-bar chip, screen lock, another projection, process
     * pressure). The projection is already dead, so only local teardown happens here.
     */
    private fun onProjectionStoppedBySystem() {
        session = null
        endPreviewSession()
        stopAnalysis()
        _state.value = CaptureState(capturing = false, message = CaptureMessage.STOPPED_BY_SYSTEM)
        removeForegroundNotification()
        stopSelf()
    }

    /** App-initiated stop: the notification action, or [stop] from the UI. */
    private fun stopCapture() {
        session?.stopByApp()
        session = null
        endPreviewSession()
        stopAnalysis()
        _state.value = CaptureState(capturing = false)
        removeForegroundNotification()
        stopSelf()
    }

    private fun fail(message: CaptureMessage) {
        _state.value = CaptureState(capturing = false, message = message)
        session?.stopByApp()
        session = null
        endPreviewSession()
        stopAnalysis()
        removeForegroundNotification()
        stopSelf()
    }

    /**
     * Ends analysis for the capture session that has ended.
     *
     * One call handles the whole teardown: the tap is detached and closed (returning any frame the
     * drain never took), and only then is the engine stopped, so its ordered pool disposal still runs
     * behind the last queued drain. Idempotent, so every stop path may call it - including paths that
     * never got as far as starting analysis.
     */
    private fun stopAnalysis() {
        AnalysisRuntime.stopCapture()
    }

    /**
     * Registers a new capture session with [CapturePreview] and returns its token. Every frame the
     * session publishes carries it, so frames still in flight when the session ends are dropped.
     */
    private fun startPreviewSession(): Long {
        val token = CapturePreview.startSession()
        previewSession = token
        return token
    }

    /**
     * Retires this session's token and clears the preview. Nothing left over from a stopped session
     * can survive into the next one.
     */
    private fun endPreviewSession() {
        val token = previewSession
        previewSession = 0L
        if (token != 0L) {
            CapturePreview.stopSession(token)
        }
    }

    private fun removeForegroundNotification() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /**
     * Size to capture, in pixels, plus the density to report to the virtual display, or null when
     * the platform would not tell us.
     *
     * A `Service` is **not** a visual context: `Context.getDisplay()`, `Context.display`, and
     * `createWindowContext(display, ...)` all throw `UnsupportedOperationException` ("Tried to
     * obtain display from a Context not associated with one") on API 30+. So the display is
     * resolved through `DisplayManager`, and a display-associated context is created with
     * `createDisplayContext()`, which is legal from any context and works on API 37.
     *
     * `WindowManager.getMaximumWindowMetrics()` is then the documented way to size a projection:
     * it reports the whole display even when our own UI is not full screen. It needs API 30, so
     * older releases fall back to the resources of the same display context.
     */
    private fun captureSize(): Triple<Int, Int, Int>? {
        return try {
            val display = getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
            val displayContext = display?.let { createDisplayContext(it) } ?: this

            val configurationDpi = displayContext.resources.configuration.densityDpi
            val metricsDpi = displayContext.resources.displayMetrics.densityDpi
            val densityDpi = when {
                configurationDpi > 0 -> configurationDpi
                metricsDpi > 0 -> metricsDpi
                else -> resources.displayMetrics.densityDpi
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = displayContext.getSystemService(WindowManager::class.java)
                    ?.maximumWindowMetrics
                    ?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return Triple(bounds.width(), bounds.height(), densityDpi)
                }
            }

            // API 26-29, or a WindowManager that could not answer: the display context's own
            // metrics describe the same display, without the deprecated Display APIs.
            val metrics = displayContext.resources.displayMetrics
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
            Triple(metrics.widthPixels, metrics.heightPixels, densityDpi)
        } catch (e: RuntimeException) {
            // e.g. UnsupportedOperationException from a context that is still not display-bound.
            Log.e(TAG, "Unable to read the display metrics", e)
            null
        }
    }

    private fun createNotificationChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.capture_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.capture_channel_description)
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
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_carrom)
            .setContentTitle(getString(R.string.capture_notification_title))
            .setContentText(getString(R.string.capture_notification_text))
            .setContentIntent(openApp)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.capture_notification_action_stop), stop)
            .build()
    }

    companion object {
        private const val TAG = "ScreenCaptureService"

        private const val ACTION_STOP = "com.robin.carromai.action.STOP_CAPTURE"
        private const val EXTRA_RESULT_CODE = "com.robin.carromai.extra.CAPTURE_RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "com.robin.carromai.extra.CAPTURE_RESULT_DATA"

        /** Its own channel and id so it can never collide with the bubble's notification. */
        private const val CHANNEL_ID = "carrom_capture"
        private const val NOTIFICATION_ID = 1002

        private val _state = MutableStateFlow(CaptureState())

        /** Observable capture state. Survives the Activity, resets with the process. */
        val state: StateFlow<CaptureState> = _state.asStateFlow()

        /**
         * Starts capture from a granted consent.
         *
         * Must be called from visible UI: the consent dialog comes from an Activity, and since
         * API 31 a foreground service cannot be started from the background.
         *
         * @return false when the system refused the service start; [state] carries the reason.
         */
        fun start(context: Context, resultCode: Int, resultData: Intent): Boolean {
            _state.value = CaptureState()
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: RuntimeException) {
                // ForegroundServiceStartNotAllowedException (API 31+, background start) or
                // SecurityException (manifest permission missing).
                Log.e(TAG, "Android refused to start the capture foreground service", e)
                _state.value = CaptureState(
                    capturing = false,
                    message = CaptureMessage.FOREGROUND_START_FAILED,
                )
                false
            }
        }

        /** Stops capture and its notification. Triggers [onDestroy], which cleans up. */
        fun stop(context: Context): Boolean =
            context.stopService(Intent(context, ScreenCaptureService::class.java))

        /** The consent dialog was dismissed or denied, so no service was ever started. */
        fun onConsentDenied() {
            _state.value = CaptureState(capturing = false, message = CaptureMessage.CONSENT_DENIED)
        }

        /** The device has no MediaProjectionManager / consent activity to show. */
        fun onConsentUnavailable() {
            _state.value = CaptureState(
                capturing = false,
                message = CaptureMessage.CONSENT_UNAVAILABLE,
            )
        }
    }
}
