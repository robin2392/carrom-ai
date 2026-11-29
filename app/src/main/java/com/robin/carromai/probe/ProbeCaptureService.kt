package com.robin.carromai.probe

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * THROWAWAY PROBE — M2.3.3 assumptions A4–A6 plus the safe teardown lifecycle. Delete once the
 * assumptions are recorded.
 *
 * Revision 2. Revision 1 crashed during teardown with
 * `IllegalStateException: Image is already closed`: it called `ImageReader.close()` while a frame
 * callback on the reader's own thread was still reading an `Image`. Detaching the listener does not
 * stop a callback that has already been dispatched, so closing there invalidated the `Image` under
 * the running callback. This revision therefore implements the order the proposal prescribes in
 * §18.2 and that `FrameReader` must also honour:
 *
 * 1. detach the listener — no *new* callback is dispatched;
 * 2. `HandlerThread.quitSafely()` — already-queued work finishes, nothing new starts;
 * 3. wait for the reader thread to terminate (`join` with a generous bound);
 * 4. verify `thread.isAlive == false` — this, not the stop request, is the only proof;
 * 5. only then `ImageReader.close()`;
 * 6. then `Surface.release()`;
 * 7. then the projection/worker cleanup, verified from a thread that is not the worker itself.
 *
 * If step 4 cannot be established, the reader and its surface are **retained** and the failure is
 * reported. Nothing is force-closed.
 *
 * Frame delivery is the only evidence that counts: an API call returning without throwing proves
 * nothing about the surface actually being consumed.
 */
class ProbeCaptureService : Service() {

    private val readers = ArrayList<ReaderHolder>()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null

    /** Guards against a second reporter thread; the script may bail out on several paths. */
    private val reporterStarted = AtomicBoolean(false)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            log("PROBE projection.onStop (system ended the capture)")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            log("PROBE no intent (restart without consent) — stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            log("PROBE missing consent — stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!promoteToForeground()) {
            log("PROBE foreground promotion failed — stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = try {
            manager?.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            log("PROBE getMediaProjection threw: $t")
            null
        }

        if (projection == null) {
            log("PROBE no projection — stopping")
            stopSelfSafely()
            return START_NOT_STICKY
        }

        val thread = HandlerThread("probe-worker").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        workerHandler = handler
        handler.post { runScript() }

        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- script

    /** Counters carried from the script to the reporter thread. */
    private class Outcome(
        var failures: Int = 0,
        var swaps: Int = 0,
        var resumed: Int = 0,
        var heapStart: Long = 0L,
    )

    private fun runScript() {
        val startedAt = SystemClock.elapsedRealtime()
        val outcome = try {
            script()
        } catch (t: Throwable) {
            log("PROBE FATAL uncaught in script: $t")
            Outcome(failures = 1)
        }
        startReporter(startedAt, outcome)
    }

    private fun script(): Outcome {
        val o = Outcome()
        val size = captureSize()
        if (size == null) {
            log("PROBE FATAL unable to read display metrics")
            o.failures++
            return o
        }
        val (w, h, dpi) = size
        o.heapStart = Debug.getNativeHeapAllocatedSize()
        log(
            "PROBE start: size=${w}x$h dpi=$dpi sdk=${Build.VERSION.SDK_INT} nativeHeap=${o.heapStart} " +
                "teardownOrder=detach>quitSafely>join>verify>close>release",
        )

        projection!!.registerCallback(projectionCallback, workerHandler)

        // ---- baseline session ------------------------------------------
        val first = openReader("R0", w, h)
        if (first == null) {
            log("PROBE FATAL could not create the first ImageReader")
            o.failures++
            return o
        }

        val created = timed("createVirtualDisplay ${w}x$h") {
            projection!!.createVirtualDisplay(
                "probe",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                first.surface,
                null,
                workerHandler,
            )
        }
        if (created == null) {
            log("PROBE FATAL createVirtualDisplay returned null")
            o.failures++
            return o
        }
        display = created

        if (!awaitFrames(first, 20, 5_000)) {
            o.failures++
            log("PROBE FAIL baseline: only ${first.frames.get()} frames on ${first.label}")
        } else {
            log("PROBE OK baseline: ${first.frames.get()} frames on ${first.label}")
        }

        // ---- A4: detach the producer -----------------------------------
        val framesBeforeDetach = first.frames.get()
        val detached = timed("A4 display.setSurface(null)") {
            display!!.setSurface(null)
            true
        }
        log("PROBE A4 setSurface(null) accepted=${detached != null}")
        if (detached == null) o.failures++

        Thread.sleep(800)
        val late = first.frames.get() - framesBeforeDetach
        log(
            "PROBE A4 frames during 800ms with no surface: $late " +
                "(frames already queued at detach time are expected; 0 is not required)",
        )

        // ---- resize to the rotated geometry ----------------------------
        val rotated = timed("resize $h x $w") {
            display!!.resize(h, w, dpi)
            true
        }
        log("PROBE resize accepted=${rotated != null}")
        if (rotated == null) o.failures++

        // ---- A6: second reader while the first still exists -------------
        val second = timed("A6 create ImageReader R1 ${h}x$w") { openReader("R1", h, w) }
        log("PROBE A6 second reader created while R0 exists: ${second != null}")
        if (second == null) {
            o.failures++
            return o
        }

        // ---- revision-2 fix: drain R0 before closing it -----------------
        o.safeClose(first)

        // ---- A5: attach the replacement surface -------------------------
        val attached = timed("A5 display.setSurface(R1)") {
            display!!.setSurface(second.surface)
            true
        }
        log("PROBE A5 setSurface(new) accepted=${attached != null}")
        if (attached == null) {
            o.failures++
        } else {
            o.swaps++
            if (awaitFrames(second, 20, 5_000)) {
                o.resumed++
                log(
                    "PROBE OK frames resumed on R1: ${second.frames.get()} " +
                        "geometry=${second.lastWidth}x${second.lastHeight}",
                )
            } else {
                o.failures++
                log("PROBE FAIL no frames on R1 after attach (${second.frames.get()})")
            }
        }

        // ---- three consecutive create/attach/detach/drain cycles --------
        var current: ReaderHolder = requireNotNull(second)
        var tall = true // next geometry: back to the tall one first
        for (cycle in 1..3) {
            val nextW = if (tall) w else h
            val nextH = if (tall) h else w
            val label = "R${cycle + 1}"

            val next = timed("cycle $cycle create $label ${nextW}x$nextH") {
                openReader(label, nextW, nextH)
            }
            if (next == null) {
                o.failures++
                break
            }
            if (nextW != current.width || nextH != current.height) {
                val resized = timed("cycle $cycle resize $nextW x $nextH") {
                    display!!.resize(nextW, nextH, dpi)
                    true
                }
                if (resized == null) o.failures++
            }

            val swapOk = timed("cycle $cycle setSurface($label)") {
                display!!.setSurface(next.surface)
                true
            }
            if (swapOk == null) {
                o.failures++
                next.closeAndQuit(TERMINATION_TIMEOUT_MS)
                break
            }
            o.swaps++

            val gotFrames = awaitFrames(next, 10, 5_000)
            if (gotFrames) o.resumed++ else o.failures++
            log(
                "PROBE cycle $cycle: attached $label frames=${next.frames.get()} " +
                    "resumed=$gotFrames geometry=${next.lastWidth}x${next.lastHeight}",
            )

            val detachOk = timed("cycle $cycle setSurface(null)") {
                display!!.setSurface(null)
                true
            }
            if (detachOk == null) o.failures++

            val beforeResidual = current.frames.get()
            Thread.sleep(300)
            log(
                "PROBE cycle $cycle: residual frames on ${current.label} after detach = " +
                    "${current.frames.get() - beforeResidual}",
            )

            o.safeClose(current)
            current = next
            tall = !tall
        }

        // ---- the surviving reader still works after all the churn --------
        // The last cycle detached the producer, so re-attach and require frames.
        val reattach = timed("post-cycle setSurface(${current.label})") {
            display!!.setSurface(current.surface)
            true
        }
        if (reattach == null) {
            o.failures++
        } else if (awaitFrames(current, 10, 5_000)) {
            log(
                "PROBE OK post-cycle reader ${current.label} still delivers: " +
                    "${current.frames.get()} frames geometry=${current.lastWidth}x${current.lastHeight}",
            )
        } else {
            o.failures++
            log("PROBE FAIL post-cycle reader ${current.label} got ${current.frames.get()} frames")
        }

        // ---- teardown (display first, then the last reader) --------------
        val displayReleased = timed("teardown display.release()") {
            display!!.release()
            display = null
            true
        }
        log("PROBE teardown display released=${displayReleased != null}")
        if (displayReleased == null) o.failures++

        o.safeClose(current)

        return o
    }

    /** Close one reader with the safe order and record the result on the outcome. */
    private fun Outcome.safeClose(reader: ReaderHolder) {
        val start = SystemClock.elapsedRealtimeNanos()
        val clean = reader.closeAndQuit(TERMINATION_TIMEOUT_MS)
        val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
        log(
            "PROBE safe close ${reader.label}: took=${micros}us closed=$clean " +
                "threadAlive=${reader.thread.isAlive}",
        )
        if (!clean) failures++
    }

    /**
     * Runs on its **own** thread, never on `probe-worker`, so `probe-worker` liveness is measured
     * from outside the thread being measured. Everything left over is released here in the order
     * the report must verify.
     */
    private fun startReporter(startedAt: Long, o: Outcome) {
        if (!reporterStarted.compareAndSet(false, true)) return

        Thread({
            val cleanup = ArrayList<String>()

            // 1. stop the producer, if the script left one behind
            runCatching { display?.release() }.onFailure { cleanup += "display.release: $it" }
            display = null

            // 2. every reader: drain-verify-close (idempotent; already-closed readers pass through)
            for (reader in readers.toList()) {
                if (!reader.closeAndQuit(TERMINATION_TIMEOUT_MS)) {
                    cleanup += "${reader.label} retained: reader thread not terminated"
                }
                if (reader.thread.isAlive) cleanup += "${reader.label} thread still alive"
            }

            // 3. unregister, 4. stop projection
            runCatching { projection?.unregisterCallback(projectionCallback) }
                .onFailure { cleanup += "unregisterCallback: $it" }
            runCatching { projection?.stop() }.onFailure { cleanup += "projection.stop: $it" }
            projection = null

            // 5. quit the worker, 6. verify its termination from this independent thread
            val worker = workerThread
            val joinStart = SystemClock.elapsedRealtime()
            runCatching { worker?.quitSafely() }
            val selfJoin = worker != null && worker === Thread.currentThread()
            var joined = false
            if (worker != null && !selfJoin) {
                worker.join(WORKER_JOIN_TIMEOUT_MS)
                joined = !worker.isAlive
            }
            val joinMs = SystemClock.elapsedRealtime() - joinStart
            log(
                "PROBE worker termination: joined=$joined joinMs=$joinMs " +
                    "aliveAfter=${worker?.isAlive} selfJoin=$selfJoin",
            )
            if (!joined) cleanup += "probe-worker termination unverified"
            workerThread = null
            workerHandler = null

            val heapEnd = Debug.getNativeHeapAllocatedSize()
            log(
                "PROBE heap native start=${o.heapStart} end=$heapEnd " +
                    "delta=${heapEnd - o.heapStart} (observation only — not a leak test)",
            )
            log(
                "PROBE readers: " + readers.joinToString { reader ->
                    "${reader.label}(frames=${reader.frames.get()}, " +
                        "geometry=${reader.lastWidth}x${reader.lastHeight}, " +
                        "closedCleanly=${reader.closedCleanly}, alive=${reader.thread.isAlive}, " +
                        "frameErrors=${reader.frameErrors.get()})"
                },
            )
            val frameErrors = readers.sumOf { it.frameErrors.get() }
            if (frameErrors > 0) cleanup += "frame handler exceptions: $frameErrors"

            val elapsed = SystemClock.elapsedRealtime() - startedAt
            log(
                "PROBE_SUMMARY elapsedMs=$elapsed swaps=${o.swaps} framesResumed=${o.resumed} " +
                    "failures=${o.failures} readers=${readers.size} " +
                    "frameErrors=$frameErrors workerJoined=$joined " +
                    "cleanup=${if (cleanup.isEmpty()) "clean" else cleanup.toString()}",
            )
            log("PROBE_DONE")

            stopSelfSafely()
        }, "probe-reporter").start()
    }

    // ------------------------------------------------------------- helpers

    private fun openReader(label: String, width: Int, height: Int): ReaderHolder? {
        val holder = ReaderHolder(label, width, height)
        return try {
            holder.open()
            readers += holder
            log("PROBE opened $label ${width}x$height thread=${holder.thread.name}")
            holder
        } catch (t: Throwable) {
            log("PROBE opening $label ${width}x$height failed: $t")
            holder.closeAndQuit(TERMINATION_TIMEOUT_MS)
            null
        }
    }

    private fun awaitFrames(reader: ReaderHolder, target: Long, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (reader.frames.get() >= target) return true
            Thread.sleep(20)
        }
        return reader.frames.get() >= target
    }

    private inline fun <T> timed(what: String, block: () -> T): T? {
        val start = SystemClock.elapsedRealtimeNanos()
        return try {
            val result = block()
            val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
            log("PROBE timing: $what took ${micros}us")
            result
        } catch (t: Throwable) {
            val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
            log("PROBE EXCEPTION: $what threw after ${micros}us: $t")
            null
        }
    }

    private fun captureSize(): Triple<Int, Int, Int>? = try {
        val displayManager = getSystemService(DisplayManager::class.java)
        val target = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val context = target?.let { createDisplayContext(it) } ?: this
        val dpi = context.resources.configuration.densityDpi
        val bounds = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val metrics = context.resources.displayMetrics
            Triple(metrics.widthPixels, metrics.heightPixels, dpi)
        }
    } catch (t: Throwable) {
        log("PROBE captureSize threw: $t")
        null
    }

    private fun promoteToForeground(): Boolean {
        val manager = getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Surface swap probe", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Surface swap probe running")
            .setContentText("Throwaway M2.3.3 A4-A6 probe")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            log("PROBE startForeground threw: $t")
            false
        }
    }

    private fun stopSelfSafely() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    /**
     * Destroy path, on the main thread: request shutdown without blocking it. The reader's own
     * looper performs the close, which is safe because no callback can run concurrently with it.
     * Nothing here joins, so the UI thread is never held.
     */
    override fun onDestroy() {
        log("PROBE onDestroy")
        runCatching { display?.release() }
        display = null
        for (reader in readers.toList()) runCatching { reader.requestAsyncShutdown() }
        runCatching { projection?.stop() }
        projection = null
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    // -------------------------------------------------------------- types

    /** One `ImageReader` + its own looper thread, mirroring the production ownership model. */
    private inner class ReaderHolder(val label: String, val width: Int, val height: Int) {

        lateinit var reader: ImageReader
        lateinit var thread: HandlerThread
        lateinit var surface: Surface

        val frames = AtomicLong()
        val frameErrors = AtomicLong()

        @Volatile
        var lastWidth: Int = 0

        @Volatile
        var lastHeight: Int = 0

        @Volatile
        var lastRowStride: Int = 0

        @Volatile
        var lastPixelStride: Int = 0

        @Volatile
        var closedCleanly: Boolean = false

        private val shutdownStarted = AtomicBoolean(false)

        fun open() {
            thread = HandlerThread("probe-reader-$label").apply { start() }
            val handler = Handler(thread.looper)
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ source ->
                val image = try {
                    source.acquireLatestImage()
                } catch (t: Throwable) {
                    frameErrors.incrementAndGet()
                    log("PROBE $label acquireLatestImage threw: $t")
                    null
                }
                if (image != null) {
                    val n = frames.incrementAndGet()
                    try {
                        val imageWidth = image.width
                        val imageHeight = image.height
                        image.planes.firstOrNull()?.let { plane ->
                            lastRowStride = plane.rowStride
                            lastPixelStride = plane.pixelStride
                        }
                        lastWidth = imageWidth
                        lastHeight = imageHeight
                        log(
                            "PROBE frame reader=$label n=$n image=${imageWidth}x$imageHeight " +
                                "stride=$lastRowStride pixel=$lastPixelStride",
                        )
                    } catch (t: Throwable) {
                        // Instrumentation, not a safety net: a throw here is exactly the defect
                        // revision 1 hit, so it is counted and reported instead of killing the process.
                        frameErrors.incrementAndGet()
                        log("PROBE $label frame handler threw on frame $n: $t")
                    } finally {
                        runCatching { image.close() }
                    }
                }
            }, handler)
            surface = reader.surface
        }

        /**
         * detach → quitSafely → wait → verify → close → release.
         *
         * Returns `true` only when the reader thread is provably dead and the resources were closed.
         * On any doubt the resources are retained: an unverified close is exactly what crashed
         * revision 1.
         */
        fun closeAndQuit(timeoutMs: Long): Boolean {
            if (closedCleanly) return true

            val first = shutdownStarted.compareAndSet(false, true)
            if (first) {
                runCatching { reader.setOnImageAvailableListener(null, null) }
                    .onFailure { log("PROBE $label detach listener threw: $it") }
                thread.quitSafely()
            }

            if (Thread.currentThread() === thread) {
                log("PROBE $label closeAndQuit called ON its own thread — refusing to join or close")
                return false
            }
            if (timeoutMs <= 0L || !first) {
                // A second caller while a shutdown is already in flight: report the current state
                // instead of closing on a guess.
                log("PROBE $label closeAndQuit already in progress; alive=${thread.isAlive}")
                return closedCleanly
            }

            try {
                thread.join(timeoutMs)
            } catch (t: Throwable) {
                log("PROBE $label join threw: $t")
            }

            if (thread.isAlive) {
                log(
                    "PROBE $label NOT closed: reader thread still alive after ${timeoutMs}ms — " +
                        "reader and surface retained",
                )
                return false
            }

            runCatching { reader.close() }
                .onFailure { log("PROBE $label reader.close threw: $it"); return false }
            runCatching { surface.release() }
                .onFailure { log("PROBE $label surface.release threw: $it") }
            closedCleanly = true
            log("PROBE $label closed AFTER thread termination (alive=false)")
            return true
        }

        /** Main-thread destroy path: no join, close on the reader's own looper, then quit. */
        fun requestAsyncShutdown() {
            if (closedCleanly) return
            if (!shutdownStarted.compareAndSet(false, true)) return
            runCatching { reader.setOnImageAvailableListener(null, null) }
            val posted = runCatching {
                Handler(thread.looper).post {
                    runCatching { reader.close() }
                    runCatching { surface.release() }
                    closedCleanly = true
                    log("PROBE $label closed on its own looper (async destroy path)")
                    thread.quitSafely()
                }
            }.getOrDefault(false)
            if (posted == false) {
                log("PROBE $label async shutdown post failed — resources retained")
                return
            }
            log("PROBE $label async shutdown posted (no join, main thread not blocked)")
        }
    }

    companion object {
        const val TAG = "SurfaceSwapProbe"
        const val EXTRA_RESULT_CODE = "probe.resultCode"
        const val EXTRA_RESULT_DATA = "probe.resultData"

        /** Generous bound: a stuck reader must be reported, not force-closed. */
        private const val TERMINATION_TIMEOUT_MS = 5_000L
        private const val WORKER_JOIN_TIMEOUT_MS = 5_000L

        private const val CHANNEL_ID = "probe_surface_swap"
        private const val NOTIFICATION_ID = 4321

        private fun log(message: String) {
            Log.i(TAG, "$message [thread=${Thread.currentThread().name}]")
        }
    }
}
