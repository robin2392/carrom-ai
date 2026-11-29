package com.robin.carromai.overlay

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.robin.carromai.capture.ScreenCaptureService
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.screen.AnalyzeRequest
import com.robin.carromai.vision.screen.AnalysisResult
import com.robin.carromai.vision.screen.MatchConfig
import com.robin.carromai.vision.screen.PlanningBlocker
import com.robin.carromai.vision.screen.VisualSample

/**
 * The floating assistant: a bubble that opens into the control panel.
 *
 * ### The bubble
 * Collapsed it is the 64 dp circle that has always been there, and a tap opens the panel. Everything
 * outside it stays touchable for the carrom game - the overlay window is `WRAP_CONTENT` and
 * not-focusable - so opening the panel costs the game nothing.
 *
 * ### The panel
 * - **Analyse** asks for one analysis right now ([AnalyzeRequest]): the next captured frame is read
 *   in full - board, pockets, coins, queen, HUD and the user's striker - and the verdict appears
 *   below. The panel steps out of the way for that one frame ([BubblePanel]): an open panel covers
 *   the board's top corners, which is exactly what the quad fit needs. No turn detection, avatar
 *   highlight or countdown is involved, by design.
 * - **My coins / Opponent coins** are the manual match configuration ([MatchConfig]). Choosing a
 *   group here *overrides* the HUD puck-icon reading: the person looking at the board knows better
 *   than a colour measurement, and ownership is what a shot planner needs.
 *
 * The window is sized to this content, so collapsing it gives the screen back immediately.
 */
@Composable
fun CarromBubble(modifier: Modifier = Modifier) {
    val expanded by BubblePanel.expanded.collectAsState()

    if (!expanded) {
        Surface(
            modifier = modifier
                .size(64.dp)
                .clickable { BubblePanel.open() },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
            shadowElevation = 8.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = "AI",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        return
    }

    val analysis by AnalyzeRequest.result.collectAsState()
    val capture by ScreenCaptureService.state.collectAsState()
    val profile by MatchConfig.profile.collectAsState()

    Surface(
        modifier = modifier.width(320.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Everything a player needs *before* reading the details stays put: the title, the
            // Analyse button and the one-line verdict. The detail below it is bounded and scrolls,
            // because the panel used to grow past the bottom of the screen - the coin fields and the
            // calibration list were simply unreachable, which read as "information is missing".
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "CarromAI",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { BubblePanel.close() }) { Text("Close") }
            }

            Button(
                onClick = { BubblePanel.analyse() },
                enabled = capture.capturing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Analyse my turn")
            }
            Text(
                text = if (capture.capturing) {
                    readinessText(analysis)
                } else {
                    "Start screen capture in CarromAI first: there is no frame to read."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (!capture.capturing || analysis?.readiness?.canPlan == false) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            Column(
                modifier = Modifier
                    .heightIn(max = DETAILS_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
            // M5: the shot plan for this analysed frame, or the reason there is none. Drawn in the
            // panel, from board coordinates, so what is shown is what was calculated.
            analysis?.let { result ->
                HorizontalDivider()
                ShotSummary(game = result.game, analysis = result)
            }

            // What the analysed frame actually resolved: profile, side, counts, striker and every
            // accepted disc with the owner that was decided for it. The refused candidates are
            // printed once, by the shot summary above; repeating them here only pushed the coin
            // descriptions off the bottom of the screen.
            analysis?.let { result ->
                HorizontalDivider()
                Text(text = "This frame", style = MaterialTheme.typography.labelLarge)
                Text(
                    text = ShotText.profileLine(result.game.playerColorMapping.profile, result.game.playerSide),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ShotText.ownershipLines(result.game).forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ShotText.discLines(result.game).forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider()

            Text(
                text = "Coin descriptions",
                style = MaterialTheme.typography.labelLarge,
            )
            ProfileField(
                label = "My coins",
                initial = profile.myDescription,
                resetToken = profile.resetToken,
                placeholder = "e.g. white",
                onChange = { MatchConfig.setMyDescription(it) },
            )
            ProfileField(
                label = "Opponent coins",
                initial = profile.opponentDescription,
                resetToken = profile.resetToken,
                placeholder = "e.g. white and green",
                onChange = { MatchConfig.setOpponentDescription(it) },
            )
            Text(
                text = "Type the colours you see; stripes too (\"white with green stripes\"). " +
                    "The app matches them against each disc's measured colours.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            profile.validation.forEach { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (line.startsWith("Automatic")) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
            TextButton(onClick = { MatchConfig.clearProfile() }) {
                Text("Reset to automatic")
            }

            // Guided calibration: pin a disc from the captured frame to a player. This is the
            // user-confirmed evidence that outranks both the description and the HUD.
            analysis?.let { result ->
                val discs = result.game.ownedDiscs
                    .filter { it.type != com.robin.carromai.vision.objects.ObjectType.STRIKER }
                    .take(6)
                if (discs.isNotEmpty()) {
                    HorizontalDivider()
                    Text(text = "Calibrate (optional)", style = MaterialTheme.typography.labelLarge)
                    discs.forEach { disc ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "#${disc.id} ${disc.palette.describe()} → ${disc.owner.label()}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            CalibrateButton("Mine") {
                                MatchConfig.addSample(
                                    DiscOwner.MINE,
                                    VisualSample.of(disc.palette, "#${disc.id}"),
                                )
                            }
                            CalibrateButton("Opp") {
                                MatchConfig.addSample(
                                    DiscOwner.OPPONENT,
                                    VisualSample.of(disc.palette, "#${disc.id}"),
                                )
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

/**
 * How tall the scrolling detail region may get.
 *
 * A phone screen is the only limit that matters here: the fixed header is roughly 190 dp, so this
 * leaves the panel short enough to show its top and bottom on a 720 dp-tall display while still
 * letting the coin fields and the calibration list be reached by scrolling.
 */
private val DETAILS_MAX_HEIGHT = 420.dp

/**
 * An editable description field.
 *
 * It owns its text. The stored profile is written on every change but **never read back into the
 * field**: a keystroke's state update arrives one frame later, and re-seeding from it is what silently
 * dropped characters and let an older value overwrite a newer one. Only a Reset (a new [resetToken])
 * re-creates the field from the stored value.
 */
@Composable
private fun ProfileField(
    label: String,
    initial: String,
    resetToken: Int,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    var text by remember(resetToken) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { updated ->
            text = updated
            onChange(updated)
        },
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CalibrateButton(text: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

/** One analysis verdict in a line: what was read, or exactly what is missing. */
private fun readinessText(analysis: AnalysisResult?): String {
    val result = analysis ?: return "Tap Analyse when it is your turn."
    val readiness = result.readiness
    if (!readiness.canPlan) {
        val blocked = "Blocked: " + readiness.blockers.joinToString(", ") { it.label() }
        // A blocked frame must say *why*, not just which rule fired: the striker blocker's text is
        // fixed, so the scan's own refusal (candidate centre, radius, failing test) is appended.
        val striker = result.game.objects?.strikerFailure
        return if (readiness.blockers.contains(PlanningBlocker.STRIKER_MISSING) && striker != null) {
            "$blocked\n$striker"
        } else {
            blocked
        }
    }
    val game = result.game
    val striker = game.myStriker?.let { "(%.2f, %.2f)".format(it.center.x, it.center.y) } ?: "missing"
    return "Ready: ${game.playerSide.label()} baseline, striker $striker\n" +
        "mine ${game.mineDiscs} / opponent ${game.opponentDiscs} / unknown ${game.unknownOwnerDiscs}"
}
