package com.robin.carromai.probe

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * THROWAWAY PROBE — M2.3.3 assumptions A4–A6 and the safe teardown order. Delete once the
 * assumptions are recorded.
 *
 * Collects MediaProjection consent and hands it to [ProbeCaptureService], which runs the scripted
 * `VirtualDisplay`/`ImageReader` surface-replacement lifecycle on the physical device and logs every
 * step under the tag [ProbeCaptureService.TAG].
 *
 * Deliberately does not touch any production capture class: no `CaptureSession`, no `FrameReader`,
 * no `ScreenCaptureService`, no `DrainGate`.
 *
 * The probe never grants consent itself. MediaProjection consent is a security decision that only
 * the person holding the device can make, so the system dialog is shown and the user taps it.
 */
class SurfaceSwapProbeActivity : ComponentActivity() {

    private lateinit var status: TextView
    private var running = false

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            running = false
            status.text = "Consent denied — nothing was captured"
            Log.i(ProbeCaptureService.TAG, "PROBE consent denied")
        } else {
            status.text = "Consent granted — probe running.\nWatch: adb logcat -s ${ProbeCaptureService.TAG}"
            startProbe(result.resultCode, data)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // A mirrored display only produces frames when the screen content changes, so a static UI
        // measures ~1 fps and makes any frame-count threshold meaningless. Keep the screen awake and
        // keep one view moving for the duration of the probe: that is the measurement condition, not
        // a product behaviour.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        status = TextView(this).apply {
            text = "Idle. Tap \"Run probe\" and accept the screen-capture dialog."
            textSize = 16f
            setPadding(48, 48, 48, 32)
        }
        val runButton = Button(this).apply {
            text = "Run probe"
            setOnClickListener { requestConsent() }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(status)
            addView(runButton)
        }

        val density = resources.displayMetrics.density
        val tickerWidth = (160 * density).toInt()
        val tickerHeight = (40 * density).toInt()
        val ticker = View(this).apply {
            setBackgroundColor(Color.parseColor("#FF3D7EFF"))
            layoutParams = FrameLayout.LayoutParams(tickerWidth, tickerHeight).apply {
                gravity = Gravity.BOTTOM or Gravity.START
            }
            translationX = -tickerWidth.toFloat()
        }
        val root = FrameLayout(this).apply {
            addView(layout)
            addView(ticker)
        }
        setContentView(root)

        ticker.post {
            val travel = (root.width - tickerWidth).coerceAtLeast(1).toFloat()
            ValueAnimator.ofFloat(0f, travel).apply {
                duration = 1_200L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { ticker.translationX = it.animatedValue as Float }
                start()
            }
            Log.i(ProbeCaptureService.TAG, "PROBE screen damage driver started (keep-screen-on)")
        }

        // Run immediately on first launch; the button allows a repeat without reinstalling.
        if (savedInstanceState == null) requestConsent()
    }

    private fun requestConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            status.text = "MediaProjectionManager unavailable"
            return
        }
        if (running) {
            status.text = "A probe session is already running"
            return
        }
        running = true
        status.text = "Requesting screen-capture consent…"
        consentLauncher.launch(screenCaptureIntent(manager))
    }

    private fun startProbe(resultCode: Int, data: Intent) {
        val intent = Intent(this, ProbeCaptureService::class.java).apply {
            putExtra(ProbeCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ProbeCaptureService.EXTRA_RESULT_DATA, data)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    /**
     * Whole-display capture on API 34+, plain capture below it — the same request the production
     * consent flow makes, so the probe exercises the same projection configuration.
     */
    private fun screenCaptureIntent(manager: MediaProjectionManager): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
}
