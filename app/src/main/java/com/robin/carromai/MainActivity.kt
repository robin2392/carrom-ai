package com.robin.carromai

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.robin.carromai.capture.CaptureMessage
import com.robin.carromai.capture.CapturePreview
import com.robin.carromai.capture.CaptureState
import com.robin.carromai.capture.PreviewFrame
import com.robin.carromai.capture.ScreenCaptureService
import com.robin.carromai.permission.OverlayPermissions
import com.robin.carromai.service.AssistantMessage
import com.robin.carromai.service.AssistantState
import com.robin.carromai.service.OverlayService
import com.robin.carromai.ui.theme.CarromAITheme
import com.robin.carromai.vision.board.BoardDebug
import com.robin.carromai.vision.screen.AnalyzeRequest
import com.robin.carromai.vision.screen.AnalysisResult
import com.robin.carromai.vision.screen.MatchConfig
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var overlayGranted by mutableStateOf(false)
    private var notificationsGranted by mutableStateOf(true)
    private var overlaySettingsUnavailable by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Loads the saved manual coin colours, so the app screen shows the same answer as the bubble.
        MatchConfig.attach(this)
        enableEdgeToEdge()
        setContent {
            CarromAITheme {
                val assistantState by OverlayService.state.collectAsState()
                // Capture state lives in its own flow: the two services are independent.
                val captureState by ScreenCaptureService.state.collectAsState()
                // Same reasoning for the preview: it is published into a process-wide flow, so the
                // Activity never needs (and never stores) a reference to the capture service.
                val previewFrame by CapturePreview.frame.collectAsState()
                // Board detection diagnostics: the detector publishes a rendered snapshot, the same
                // way the capture layer publishes its preview.
                val boardSnapshot by BoardDebug.snapshot.collectAsState()
                // The last user-triggered analysis: one tap, one frame, one answer.
                val analysis by AnalyzeRequest.result.collectAsState()
                AssistantScreen(
                    assistantState = assistantState,
                    captureState = captureState,
                    previewFrame = previewFrame,
                    boardSnapshot = boardSnapshot,
                    analysis = analysis,
                    onAnalyze = { AnalyzeRequest.request() },
                    overlayGranted = overlayGranted,
                    notificationsGranted = notificationsGranted,
                    overlaySettingsUnavailable = overlaySettingsUnavailable,
                    onGrantOverlay = {
                        overlaySettingsUnavailable = !OverlayPermissions.requestOverlayPermission(this)
                    },
                    onPermissionsChanged = ::refreshPermissions,
                    onStartAssistant = { OverlayService.start(this) },
                    onStopAssistant = { OverlayService.stop(this) },
                )
            }
        }
    }

    /**
     * The overlay grant happens on a Settings screen that reports no result through
     * ActivityResult, so re-reading the permission when we become visible again is the only
     * reliable way to know whether the user granted it.
     */
    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    /**
     * Preview conversion is on only while this screen is visible. Capture itself is started and
     * stopped explicitly, so locking the phone or switching apps pauses the preview but keeps the
     * session running.
     *
     * Analysis is deliberately absent here: it belongs to the capture session (F1), so leaving this
     * screen neither stops the vision engine nor detaches the frame tap. Only [onStop] of the capture
     * service ends analysis.
     */
    override fun onStart() {
        super.onStart()
        CapturePreview.setUiVisible(true)
        // Rendering the detection overlay costs two small bitmaps per snapshot, so it follows the
        // screen's visibility exactly like the preview does; detection itself never depends on it.
        BoardDebug.enabled = true
    }

    override fun onStop() {
        // Set before super.onStop() so no frame is published for a screen that is already leaving.
        // Analysis keeps running: it reads capture frames, not this screen.
        CapturePreview.setUiVisible(false)
        BoardDebug.enabled = false
        super.onStop()
    }

    private fun refreshPermissions() {
        overlayGranted = OverlayPermissions.canDrawOverlays(this)
        notificationsGranted = OverlayPermissions.canPostNotifications(this)
    }
}

@Composable
private fun AssistantScreen(
    assistantState: AssistantState,
    captureState: CaptureState,
    previewFrame: PreviewFrame?,
    boardSnapshot: BoardDebug.Snapshot?,
    analysis: AnalysisResult?,
    onAnalyze: () -> Unit,
    overlayGranted: Boolean,
    notificationsGranted: Boolean,
    overlaySettingsUnavailable: Boolean,
    onGrantOverlay: () -> Unit,
    onPermissionsChanged: () -> Unit,
    onStartAssistant: () -> Unit,
    onStopAssistant: () -> Unit,
) {
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { onPermissionsChanged() }

    val context = LocalContext.current
    val projectionManager = remember {
        context.getSystemService(MediaProjectionManager::class.java)
    }

    // MediaProjection consent is an Activity result, unlike the overlay permission (a Settings
    // screen) and unlike POST_NOTIFICATIONS (a runtime permission).
    val consentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            // The consent Intent is single-use: hand it straight to the service and forget it.
            // Storing it (e.g. across a rotation) and reusing it throws SecurityException on 14+.
            ScreenCaptureService.start(context, result.resultCode, data)
        } else {
            ScreenCaptureService.onConsentDenied()
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.main_title),
                style = MaterialTheme.typography.headlineLarge,
            )
            Text(
                text = stringResource(R.string.main_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            PermissionCard(
                title = stringResource(R.string.permission_overlay_title),
                description = stringResource(R.string.permission_overlay_description),
                granted = overlayGranted,
                onGrant = onGrantOverlay,
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionCard(
                    title = stringResource(R.string.permission_notifications_title),
                    description = stringResource(R.string.permission_notifications_description),
                    granted = notificationsGranted,
                    onGrant = {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                )
            }

            if (overlaySettingsUnavailable) {
                Text(
                    text = stringResource(R.string.settings_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            Text(
                text = if (assistantState.running) {
                    stringResource(R.string.status_running)
                } else {
                    stringResource(R.string.status_stopped)
                },
                style = MaterialTheme.typography.titleMedium,
            )

            assistantState.message?.let { message ->
                Text(
                    text = stringResource(message.textRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (assistantState.running) {
                Button(onClick = onStopAssistant, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.action_stop))
                }
            } else {
                Button(
                    onClick = onStartAssistant,
                    enabled = overlayGranted,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.action_start))
                }
                if (!overlayGranted) {
                    Text(
                        text = stringResource(R.string.start_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = stringResource(R.string.bubble_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            CaptureSection(
                captureState = captureState,
                onStartCapture = {
                    val manager = projectionManager
                    if (manager == null) {
                        ScreenCaptureService.onConsentUnavailable()
                    } else {
                        consentLauncher.launch(screenCaptureIntent(manager))
                    }
                },
                onStopCapture = { ScreenCaptureService.stop(context) },
            )

            HorizontalDivider()

            AnalyzeSection(analysis = analysis, capturing = captureState.capturing, onAnalyze = onAnalyze)

            HorizontalDivider()

            PreviewSection(previewFrame)

            HorizontalDivider()

            BoardSection(boardSnapshot)
        }
    }
}

/**
 * Milestone 4.5: the user-triggered analysis.
 *
 * One button, one frame. The card answers the two questions the product cares about: can a shot be
 * planned from this frame, and if not, what exactly is missing. The active turn appears only as one of
 * the warnings, because the tap - not the HUD - is what asked for the analysis.
 */
@Composable
private fun AnalyzeSection(
    analysis: AnalysisResult?,
    capturing: Boolean,
    onAnalyze: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.analyze_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.analyze_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onAnalyze, enabled = capturing, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.analyze_action))
        }
        if (!capturing) {
            Text(
                text = stringResource(R.string.analyze_capture_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (analysis == null) {
                    Text(
                        text = stringResource(R.string.analyze_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val game = analysis.game
                    val readiness = game.readiness
                    Text(
                        text = stringResource(if (readiness.canPlan) R.string.analyze_ready else R.string.analyze_blocked),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (readiness.canPlan) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                    readiness.blockers.forEach { blocker ->
                        Text(
                            text = "- ${blocker.label()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    readiness.warnings.forEach { warning ->
                        Text(
                            text = "- $warning",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "frame %dx%d, %.0f ms after the tap",
                            game.screen?.layout?.screenWidth ?: 0,
                            game.screen?.layout?.screenHeight ?: 0,
                            analysis.latencyMs,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "coins: %d brighter / %d darker (+queen %s)",
                            game.objects?.whiteCount ?: 0,
                            game.objects?.blackCount ?: 0,
                            if (game.queenState == com.robin.carromai.vision.screen.QueenState.ON_BOARD) "on board" else game.queenState.label(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "ownership: user %s / opponent %s (from %s)",
                            game.userCoinColour.label(),
                            game.opponentCoinColour.label(),
                            game.playerColorMapping.source.label(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "remaining: user %s / opponent %s",
                            game.userRemainingCoins?.toString() ?: "unknown",
                            game.opponentRemainingCoins?.toString() ?: "unknown",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "my striker: %s (owner %s)",
                            game.myStriker?.let { "(%.3f, %.3f) r=%.3f".format(Locale.ROOT, it.center.x, it.center.y, it.radius) }
                                ?: "not found",
                            game.myStriker?.owner?.label() ?: "-",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    game.objects?.baselineNotes?.forEach { note ->
                        Text(
                            text = "striker scan: $note",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Milestone 3 diagnostics: the detected board, its playable surface, the four ordered corners, the
 * pocket centres and the rectified (top-down) board.
 *
 * Deliberately a card next to the existing diagnostics preview, not a new screen and not something in
 * the floating bubble: this is how the board detection is inspected while the game runs elsewhere.
 */
@Composable
private fun BoardSection(snapshot: BoardDebug.Snapshot?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.board_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.board_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (snapshot == null) {
                    Text(
                        text = stringResource(R.string.board_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(text = snapshot.title, style = MaterialTheme.typography.titleSmall)
                    snapshot.lines.forEach { line ->
                        Text(text = line, style = MaterialTheme.typography.bodySmall)
                    }
                    Image(
                        bitmap = snapshot.overlay.asImageBitmap(),
                        contentDescription = stringResource(R.string.board_overlay_description),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    snapshot.rectified?.let { rectified ->
                        Text(
                            text = stringResource(R.string.board_rectified_description),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Image(
                            bitmap = rectified.asImageBitmap(),
                            contentDescription = stringResource(R.string.board_rectified_description),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    snapshot.objects?.let { objects ->
                        Text(
                            text = stringResource(R.string.board_objects_description),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Image(
                            bitmap = objects.asImageBitmap(),
                            contentDescription = stringResource(R.string.board_objects_description),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    snapshot.objectLines.forEach { line ->
                        Text(text = line, style = MaterialTheme.typography.bodySmall)
                    }
                    snapshot.screen?.let { screen ->
                        Text(
                            text = "Match HUD (M4.4)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Image(
                            bitmap = screen.asImageBitmap(),
                            contentDescription = "Full screen with the measured HUD regions",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    snapshot.screenLines.forEach { line ->
                        Text(text = line, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/**
 * Android 14+ lets the user share a single app window instead of the whole screen. A carrom board
 * needs the whole display, so the default-display config is requested where it exists.
 */
private fun screenCaptureIntent(manager: MediaProjectionManager): Intent =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
    } else {
        manager.createScreenCaptureIntent()
    }

/** Capture controls. Deliberately separate from the bubble controls above it. */
@Composable
private fun CaptureSection(
    captureState: CaptureState,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.capture_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.capture_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = if (captureState.capturing) {
                stringResource(R.string.capture_status_running)
            } else {
                stringResource(R.string.capture_status_stopped)
            },
            style = MaterialTheme.typography.titleSmall,
        )

        captureState.message?.let { message ->
            Text(
                text = stringResource(message.textRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (captureState.capturing) {
            Button(onClick = onStopCapture, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_stop_capture))
            }
        } else {
            Button(onClick = onStartCapture, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_start_capture))
            }
        }

        Text(
            text = stringResource(R.string.capture_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Temporary diagnostic preview for Milestone 2.2: the latest converted frame plus what the
 * pipeline observed about it. Deliberately not the bubble and not a floating overlay.
 *
 * The bitmap is drawn as-is and never recycled here: it was published as an immutable hand-off, and
 * a newer frame replaces the whole state instead of being painted into the old bitmap.
 */
@Composable
private fun PreviewSection(preview: PreviewFrame?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.preview_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.preview_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (preview == null) {
                    Text(
                        text = stringResource(R.string.preview_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val info = preview.info
                    Image(
                        bitmap = preview.bitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.preview_content_description),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            // The bitmap is the frame scaled by a whole number, so its own ratio is
                            // the captured screen's ratio.
                            .aspectRatio(
                                if (preview.bitmap.height > 0) {
                                    preview.bitmap.width.toFloat() / preview.bitmap.height
                                } else {
                                    1f
                                },
                            ),
                    )
                    Text(
                        text = stringResource(R.string.preview_size, info.width, info.height),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.preview_pixel_format, info.pixelFormatName),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.preview_row_stride, info.rowStride),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.preview_pixel_stride, info.pixelStride),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.preview_frame_index, info.frameIndex),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.preview_dropped_frames, info.droppedFrames),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    description: String,
    granted: Boolean,
    onGrant: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (granted) {
                        stringResource(R.string.permission_granted)
                    } else {
                        stringResource(R.string.permission_not_granted)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (granted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                if (!granted) {
                    TextButton(onClick = onGrant) {
                        Text(stringResource(R.string.action_grant))
                    }
                }
            }
        }
    }
}

@get:StringRes
private val AssistantMessage.textRes: Int
    get() = when (this) {
        AssistantMessage.OVERLAY_PERMISSION_MISSING -> R.string.message_overlay_permission_missing
        AssistantMessage.START_REJECTED -> R.string.message_start_rejected
        AssistantMessage.FOREGROUND_START_FAILED -> R.string.message_foreground_start_failed
        AssistantMessage.OVERLAY_ATTACH_FAILED -> R.string.message_overlay_attach_failed
    }

@get:StringRes
private val CaptureMessage.textRes: Int
    get() = when (this) {
        CaptureMessage.CONSENT_DENIED -> R.string.message_capture_consent_denied
        CaptureMessage.CONSENT_UNAVAILABLE -> R.string.message_capture_consent_unavailable
        CaptureMessage.FOREGROUND_START_FAILED -> R.string.message_capture_foreground_failed
        CaptureMessage.PROJECTION_FAILED -> R.string.message_capture_projection_failed
        CaptureMessage.STOPPED_BY_SYSTEM -> R.string.message_capture_stopped_by_system
    }

@Preview(showBackground = true)
@Composable
private fun AssistantScreenPreview() {
    CarromAITheme {
        AssistantScreen(
            assistantState = AssistantState(running = false),
            captureState = CaptureState(),
            previewFrame = null,
            boardSnapshot = null,
            analysis = null,
            onAnalyze = {},
            overlayGranted = false,
            notificationsGranted = false,
            overlaySettingsUnavailable = false,
            onGrantOverlay = {},
            onPermissionsChanged = {},
            onStartAssistant = {},
            onStopAssistant = {},
        )
    }
}
