package com.robin.carromai.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Owns the single floating bubble window.
 *
 * The window is `WRAP_CONTENT`, so its touchable area is exactly the bubble: every touch outside it
 * lands on the carrom game underneath. It is `FLAG_NOT_FOCUSABLE` while collapsed - keyboard and back
 * stay with the game - and becomes focusable while the panel is open, because the coin-description
 * fields cannot accept typing otherwise. Dragging is handled here because moving the bubble means
 * changing [WindowManager.LayoutParams], not Compose state.
 *
 * Must be used from the main thread (the service calls it from `onStartCommand`/`onDestroy`).
 */
class OverlayWindow(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateRegistryOwner: SavedStateRegistryOwner,
) {

    private val windowManager: WindowManager =
        context.getSystemService(WindowManager::class.java)

    private var composeView: ComposeView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var focusJob: Job? = null

    /** True while the window is actually on screen, so repeated starts stay idempotent. */
    val isAttached: Boolean
        get() = composeView?.isAttachedToWindow == true

    /**
     * Adds the bubble. Returns false when the system refuses the window (permission revoked,
     * bad token) so the caller can tear the whole service down instead of silently doing nothing.
     */
    /**
     * Adds the bubble.
     *
     * @param focusableWhen when supplied, the window takes input focus while it emits `true` (the
     *   panel is open) and gives it back when it emits `false` (collapsed). Without it the window is
     *   always non-focusable, which is right for a bubble with no editable content.
     */
    fun show(
        focusableWhen: StateFlow<Boolean>? = null,
        content: @Composable () -> Unit,
    ): Boolean {
        if (isAttached) return true

        val params = createLayoutParams()
        val view = ComposeView(context).apply {
            // A window added straight to WindowManager sits outside any Activity, so the
            // composition has no lifecycle to attach to unless we install these explicitly.
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
            setContent {
                Box(
                    modifier = Modifier.pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            moveBy(dragAmount.x, dragAmount.y)
                        }
                    },
                ) {
                    content()
                }
            }
        }

        return try {
            windowManager.addView(view, params)
            composeView = view
            layoutParams = params
            focusJob = focusableWhen?.let { flow ->
                scope.launch {
                    flow.collect { focusable -> setFocusable(focusable) }
                }
            }
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "Overlay window rejected; SYSTEM_ALERT_WINDOW is missing or revoked", e)
            view.disposeComposition()
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "Overlay window rejected by the system", e)
            view.disposeComposition()
            false
        }
    }

    /** Makes the window take input focus (panel open) or give it back to the game (collapsed). */
    private fun setFocusable(focusable: Boolean) {
        val view = composeView ?: return
        val params = layoutParams ?: return
        val notModal = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        params.flags = if (focusable) notModal else notModal or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "Unable to change overlay focus", it) }
    }

    /** Removes the window and disposes the composition. Safe to call more than once. */
    fun remove() {
        focusJob?.cancel()
        focusJob = null
        scope.cancel()
        val view = composeView ?: return
        composeView = null
        layoutParams = null

        runCatching { windowManager.removeView(view) }
            .onFailure { Log.w(TAG, "Overlay window was already detached", it) }

        view.disposeComposition()
    }

    private fun moveBy(dx: Float, dy: Float) {
        val view = composeView ?: return
        val params = layoutParams ?: return

        val maxX = (screenWidth() - view.width).coerceAtLeast(0)
        val maxY = (screenHeight() - view.height).coerceAtLeast(0)
        params.x = (params.x + dx.toInt()).coerceIn(0, maxX)
        params.y = (params.y + dy.toInt()).coerceIn(0, maxY)

        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "Unable to move the overlay window", it) }
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        val margin = (16 * context.resources.displayMetrics.density).toInt()
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            // API 26+ only window type that can float above other apps. Available unconditionally
            // because minSdk is 26.
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Not focusable keeps keyboard/back with the game. Combined with WRAP_CONTENT, touches
            // outside the bubble reach the app below instead of being swallowed by a big window.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = margin
            y = margin
            title = "CarromAI bubble"
        }
    }

    private fun screenWidth(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            context.resources.displayMetrics.widthPixels
        }

    private fun screenHeight(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            context.resources.displayMetrics.heightPixels
        }

    private companion object {
        const val TAG = "OverlayWindow"
    }
}

/**
 * SavedStateRegistryOwner for a window that has no Activity behind it.
 *
 * `ComposeView` reads the lifecycle and saved-state owners from the view tree. A service context
 * provides neither, and without the saved-state owner the composition (or any `rememberSaveable`
 * inside it) fails with "ViewTreeSavedStateRegistryOwner not found".
 *
 * It owns a private [LifecycleRegistry] that stays INITIALIZED on purpose:
 * `SavedStateRegistryController.performAttach()`/`performRestore()` must run while the owner's
 * lifecycle is still INITIALIZED, and this overlay never saves instance state anyway. The lifecycle
 * that drives recomposition is the service's, installed as the separate view-tree LifecycleOwner.
 */
internal class OverlayStateOwner : SavedStateRegistryOwner {

    private val registry = LifecycleRegistry(this)

    private val controller = SavedStateRegistryController.create(this).apply {
        performAttach()
        performRestore(null)
    }

    override val lifecycle: Lifecycle
        get() = registry

    override val savedStateRegistry: SavedStateRegistry
        get() = controller.savedStateRegistry
}
