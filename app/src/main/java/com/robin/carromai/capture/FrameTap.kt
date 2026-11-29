package com.robin.carromai.capture

import java.nio.ByteBuffer

/**
 * The capture layer's only knowledge of a second consumer of each frame.
 *
 * `FrameReader` delivers a frame to this interface and imports nothing from `vision`, so the capture
 * layer never learns what the frame is used for. That keeps the dependency pointing one way: the
 * analysis code depends on capture, never the reverse.
 *
 * ### Contract, because the plane dies with the callback
 * [onFrame] is called on the capture thread, inside the `ImageReader` callback, while the `Image` is
 * still open. The [plane] is valid **only for the duration of the call**: it must not be retained,
 * must not be read later on another thread, and must not be closed (the reader owns it). Copy what
 * is needed before returning; that copy is the only way to keep pixels past this call.
 *
 * It must also be cheap and non-throwing: the capture thread is the display's frame producer, and a
 * slow or failing tap delays or ends the preview. Blocking on another thread, waiting for a lock
 * held by one, or throwing are all contract violations. Failures are contained by [deliver], but a
 * contained failure still costs this tap the frame - and a blocked tap costs everyone the frame.
 *
 * @return true when the frame was taken, false when it was declined (throttled, no buffer free,
 *   wrong geometry, closed). `false` is a normal outcome, not an error: with a two-buffer pool most
 *   frames are declined by design, which is how capture never waits for analysis.
 */
internal interface FrameTap {

    /** Called once per acquired frame on `carrom-capture`; see the type documentation. */
    fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean
}

/**
 * Delivers one frame to the tap, containing anything it throws.
 *
 * A tap is a consumer, and no consumer may end the capture stream: an exception escaping here would
 * propagate into `handleImage`, past the `finally` that closes the `Image` (so the image is still
 * closed), and the outer catch would log it as a frame failure - but the frame would be lost for the
 * preview and, worse, an `Error` would take the capture thread down with it. This function turns any
 * throwable into a reported failure instead.
 *
 * `Throwable` rather than `Exception` on purpose, matching `handleImage`'s own outer catch: the goal
 * is that a broken consumer degrades to "this tap misses a frame", never to "the display stops".
 *
 * @param onFailure receives what the tap threw. Kept as a parameter so this stays free of
 *   `android.util.Log` and can be unit-tested on the JVM.
 * @return true only when the tap actually took the frame.
 */
internal fun FrameTap?.deliver(
    info: FrameInfo,
    plane: ByteBuffer,
    onFailure: (Throwable) -> Unit = {},
): Boolean {
    val target = this ?: return false

    return try {
        target.onFrame(info, plane)
    } catch (t: Throwable) {
        onFailure(t)
        false
    }
}
