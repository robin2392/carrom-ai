package com.robin.carromai.capture

import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One preview frame as the UI sees it: the converted [bitmap] and the metadata of the frame it was
 * converted from.
 *
 * ### Bitmap ownership
 * [FrameReader] allocates the bitmap on its capture thread and hands all ownership to this store
 * the moment the callback returns. From then on the bitmap is **immutable and never recycled**:
 * the store drops its reference when a newer frame (or a session end) replaces the state, and the
 * garbage collector reclaims it. Nothing may recycle a bitmap that was published here, because
 * Compose may still be drawing it.
 */
internal data class PreviewFrame(
    val bitmap: Bitmap,
    val info: FrameInfo,
)

/**
 * Process-wide holder of the latest preview frame, observed by the app UI.
 *
 * A singleton object rather than state inside the service, for the same reason
 * `ScreenCaptureService.state` is: the UI must be able to read the preview without holding a
 * reference to the service (or the service to the Activity). Both sides live in the app process.
 *
 * ### Threading
 * Writes go through a main-looper scope, so the state swap, the staleness check and [startSession]
 * / [stopSession] all happen on the main thread, in arrival order. [publish] itself is called from
 * the capture thread and only schedules the swap.
 *
 * ### Staleness
 * [startSession] returns a token that every published frame carries. A frame whose token is no
 * longer current (the session stopped, or a newer one started before the frame was delivered) is
 * dropped, so a previous session can never repaint the preview of the next one. [PreviewSessionGate]
 * holds that rule and is unit-tested on the JVM.
 *
 * ### Visibility
 * Frames are only stored while [uiVisible] is true, although capture keeps running either way;
 * [ScreenCaptureService] reads the same flag to gate conversion in `FrameReader`.
 */
internal object CapturePreview {

    private val gate = PreviewSessionGate()

    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _frame = MutableStateFlow<PreviewFrame?>(null)

    /** Latest published preview, or null when there is none (or capture is not running). */
    val frame: StateFlow<PreviewFrame?> = _frame.asStateFlow()

    private val _uiVisible = MutableStateFlow(false)

    /** True while the app screen is visible; the only thing preview conversion depends on. */
    val uiVisible: StateFlow<Boolean> = _uiVisible.asStateFlow()

    /**
     * Opens a preview session and returns its token. Clears any frame left over from the previous
     * session before the new one can publish.
     */
    fun startSession(): Long {
        val session = gate.open()
        _frame.value = null
        return session
    }

    /**
     * Ends [session]: its in-flight frames are rejected from now on and the preview is cleared.
     * A stale token (an older session stopping after a newer one started) is ignored.
     */
    fun stopSession(session: Long) {
        if (gate.close(session)) {
            _frame.value = null
        }
    }

    /** Called by the app screen from `onStart`/`onStop`. */
    fun setUiVisible(visible: Boolean) {
        _uiVisible.value = visible
    }

    /**
     * Offers a converted frame. Called on the capture thread.
     *
     * Dropped (and left to the garbage collector) when [session] is no longer current or while the
     * UI is hidden, so a backgrounded app neither holds pixels nor wakes the main thread with work
     * that would be thrown away.
     */
    fun publish(session: Long, bitmap: Bitmap, info: FrameInfo) {
        writeScope.launch {
            if (!gate.isOpen(session)) return@launch
            if (!_uiVisible.value) return@launch
            // Replacing the value drops the previous bitmap: exactly one frame is ever retained.
            _frame.value = PreviewFrame(bitmap, info)
        }
    }
}
