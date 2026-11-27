package com.robin.carromai.permission

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * The two permissions CarromAI needs before it can float above the carrom game.
 *
 * `SYSTEM_ALERT_WINDOW` is a **special** permission: it is not part of the runtime-permission
 * dialog, so `ActivityResultContracts.RequestPermission()` can never grant it. The user grants it
 * on a dedicated Settings screen, and the only reliable signal that it changed is re-reading
 * [Settings.canDrawOverlays] once the app is visible again.
 *
 * `POST_NOTIFICATIONS` (API 33+) *is* a normal runtime permission and must be requested normally.
 */
object OverlayPermissions {

    private const val TAG = "OverlayPermissions"

    /** True when the app may add `TYPE_APPLICATION_OVERLAY` windows. */
    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    /**
     * True when the foreground-service notification will actually be visible.
     * Always true below API 33, where notifications need no permission.
     */
    fun canPostNotifications(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /**
     * Opens the "Display over other apps" screen for this package.
     *
     * OEM ROMs occasionally ship without the per-package screen, so this walks a short list of
     * fallbacks instead of assuming one intent exists.
     *
     * @return true when a settings screen was opened. When it returns false the caller should tell
     * the user how to reach the setting manually.
     */
    fun requestOverlayPermission(activity: Activity): Boolean {
        val packageUri = Uri.parse("package:${activity.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        )

        for (intent in candidates) {
            try {
                activity.startActivity(intent)
                return true
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "Settings screen unavailable: ${intent.action}", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Settings screen not permitted: ${intent.action}", e)
            }
        }

        Log.e(TAG, "No settings screen could be opened for the overlay permission")
        return false
    }
}
