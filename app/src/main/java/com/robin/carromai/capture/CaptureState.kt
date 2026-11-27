package com.robin.carromai.capture

/**
 * What the screen-capture engine is doing right now. Owned by [ScreenCaptureService].
 *
 * Deliberately a different type from `AssistantState`: the bubble and the capture engine have
 * independent lifetimes, so stopping one must never rewrite the other's UI.
 */
data class CaptureState(
    val capturing: Boolean = false,
    val message: CaptureMessage? = null,
)

/** Capture failures worth explaining to the user. An enum so the UI can localize the text. */
enum class CaptureMessage {
    CONSENT_DENIED,
    CONSENT_UNAVAILABLE,
    FOREGROUND_START_FAILED,
    PROJECTION_FAILED,
    STOPPED_BY_SYSTEM,
}
