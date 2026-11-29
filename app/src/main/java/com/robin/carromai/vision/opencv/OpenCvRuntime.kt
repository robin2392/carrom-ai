package com.robin.carromai.vision.opencv

/**
 * Loads the native OpenCV library **once**, and remembers the answer - including a failure.
 *
 * ### Why this is a class and not a static block
 * `System.loadLibrary` and `OpenCVLoader.initLocal()` are process-wide side effects whose result is
 * either "the .so is there" or an error (`UnsatisfiedLinkError` on a device without a matching ABI).
 * Loading is idempotent but **not free**: every attempt re-enters `dlopen` and, on failure, throws
 * again. So the decision is cached after the first attempt, success or failure, and the caller only
 * ever pays for it once.
 *
 * Retrying after a failure is deliberately not supported: a missing or mismatched native library
 * cannot start working later in the same process, so a retry loop would only produce a log storm on
 * every frame. A failure is reported once, [lastFailure] keeps the reason, and analysis degrades to
 * "no OpenCV" for the rest of the process - which is exactly the behaviour that keeps a broken
 * native load from taking the app down.
 *
 * `Throwable` is caught on purpose: `UnsatisfiedLinkError` is an `Error`, not an `Exception`, and it
 * is the most likely outcome of a failed load.
 *
 * Plain Kotlin with the loader injected, so both branches are JVM-tested (`OpenCvRuntimeTest`)
 * without a native library.
 */
internal class OpenCvRuntime(private val load: () -> Boolean) {

    private val lock = Any()

    private var loaded = false
    private var attempted = false
    private var failure: String? = null

    /** True only after a successful load. */
    val isLoaded: Boolean
        get() = synchronized(lock) { loaded }

    /** How many load attempts were made: at most one, ever. */
    val attempts: Int
        get() = synchronized(lock) { if (attempted) 1 else 0 }

    /** Why the load failed, for logs and diagnostics; null when it succeeded or has not run. */
    val lastFailure: String?
        get() = synchronized(lock) { failure }

    /**
     * Loads OpenCV if that has not been tried yet.
     *
     * @return true when the library is available. Repeated calls are cheap and always give the same
     *   answer; the loader itself is never called twice.
     */
    fun ensureLoaded(): Boolean {
        synchronized(lock) {
            if (loaded) return true
            // A previous attempt already decided; do not retry, and do not touch the loader again.
            if (attempted) return false

            attempted = true
            val success = try {
                load()
            } catch (t: Throwable) {
                failure = describe(t)
                false
            }

            loaded = success
            if (!success && failure == null) failure = "the OpenCV loader reported failure"
            return success
        }
    }

    private fun describe(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message ?: "no message"}"
}
