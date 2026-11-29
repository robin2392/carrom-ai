package com.robin.carromai.vision.opencv

import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core

/**
 * The one place in the app that touches the OpenCV loader and its version.
 *
 * `OpenCVLoader.initLocal()` loads the `opencv_java4` shared library that the AAR packages for the
 * app's ABIs. It is called at most once per process, from [OpenCvRuntime], and never from the main
 * thread's first frame: the first raw drain on `carrom-vision` triggers it, so the load - a few
 * milliseconds of `dlopen` - happens where the other image work happens.
 *
 * Everything here is Android-only; the caching and failure logic lives in [OpenCvRuntime] so it can
 * be tested on the JVM.
 */
internal object AndroidOpenCv {

    private const val TAG = "OpenCv"

    /** Filled by the loader on success; read by logs and diagnostics only. */
    @Volatile
    private var version: String? = null

    /** Reported once, so a missing native library does not spam Logcat on every frame. */
    private var reported = false

    /**
     * `Core.VERSION` may only be read **after** a successful load: touching any OpenCV class before
     * the native part exists throws `UnsatisfiedLinkError`, which is why the version is captured
     * inside the loader lambda rather than at class initialisation.
     */
    val runtime: OpenCvRuntime = OpenCvRuntime {
        val ok = OpenCVLoader.initLocal()
        if (ok) version = Core.VERSION
        ok
    }

    /** The OpenCV version string, or null until the library has been loaded successfully. */
    val versionName: String?
        get() = version

    /**
     * Ensures OpenCV is loaded, reporting the outcome exactly once.
     *
     * @return true when OpenCV can be used. False is an expected outcome on an ABI the AAR does not
     *   ship; analysis then keeps running without it instead of crashing.
     */
    fun ensureLoaded(): Boolean {
        val ok = runtime.ensureLoaded()
        synchronized(this) {
            if (reported) return ok
            reported = true
        }

        if (ok) {
            Log.i(TAG, "OpenCV ${version ?: "unknown"} initialised")
        } else {
            Log.e(TAG, "OpenCV is unavailable: ${runtime.lastFailure}; analysis runs without it")
        }
        return ok
    }
}
