package com.robin.carromai.overlay

import com.robin.carromai.vision.screen.AnalyzeRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether the assistant panel is open, and the Analyse hand-off that keeps it out of its own frames.
 *
 * ### Why this is not composable state
 * The overlay window is `WRAP_CONTENT`, so opening the panel resizes the window. The composition can
 * be recreated by that, and a request launched from a composable's `rememberCoroutineScope` would be
 * cancelled with it - the tap would look like it did nothing. Owning the flag and the coroutine here,
 * for the life of the process, makes the hand-off independent of any one window.
 *
 * ### Why the panel has to close first
 * The screen capture sees everything on the display, including this overlay, and the board quad is
 * fitted from its four corners. A panel sitting over the top corners of the board makes a perfectly
 * good board read as "board geometry not stable". So the panel gets out of the way for the one frame
 * it asked for, then comes back carrying that frame's verdict.
 */
internal object BubblePanel {

    /** How long the window gets to shrink back to the bubble before the frame is asked for. */
    private const val PANEL_CLEAR_MS = 1_200L

    /** How long to wait for that frame's verdict before reopening the panel regardless. */
    private const val RESULT_WAIT_MS = 7_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _expanded = MutableStateFlow(false)

    /** True while the panel is open. Read by the composition, written only here. */
    val expanded: StateFlow<Boolean> = _expanded.asStateFlow()

    fun open() {
        _expanded.value = true
    }

    fun close() {
        _expanded.value = false
    }

    /**
     * One Analyse tap: collapse, wait for the panel to leave the screen, request the frame, then
     * reopen with the result in it.
     */
    fun analyse() {
        val before = AnalyzeRequest.result.value
        _expanded.value = false
        scope.launch {
            delay(PANEL_CLEAR_MS)
            AnalyzeRequest.request()
            withTimeoutOrNull(RESULT_WAIT_MS) {
                // Reference comparison, not equality: a second tap on an unchanged board must still
                // wait for its own frame rather than match the previous, equal result.
                AnalyzeRequest.result.first { it != null && it !== before }
            }
            _expanded.value = true
        }
    }
}
