package com.robin.carromai.overlay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.shots.ShotPlan
import com.robin.carromai.vision.shots.ShotPlanner
import com.robin.carromai.vision.screen.AnalysisResult
import com.robin.carromai.vision.screen.GameState
import kotlin.math.min

/**
 * M5.4: the shot plan, drawn inside the panel.
 *
 * ### Why the diagram lives in the panel
 * A full-screen aim line would have to map board coordinates through the captured frame into the
 * overlay window's pixel space, and that mapping has not been verified on a device yet. Drawing the
 * plan in the panel uses **board coordinates only** for the picture, so the geometry shown is exactly
 * the geometry that was computed - nothing is projected, and nothing can silently disagree with the
 * numbers beside it. Full-screen drawing stays a separate step with its own verification.
 *
 * ### What it shows
 * The board square, the measured pockets, every detected coin and the queen, the recommended striker
 * position, the aim line to the ghost/contact point, and the target coin's line into its pocket. The
 * text under it repeats the numbers a player acts on: target, pocket, cut, estimated power, planning
 * confidence.
 *
 * Colours here are diagram colours, not measurements.
 */
/**
 * The plan for one analysed frame, with the frame it came from named above it.
 *
 * Passing the whole [AnalysisResult] rather than just its `GameState` is deliberate: the frame's
 * sequence id and age are part of the answer, and a plan whose frame cannot be named is exactly the
 * "plan from another capture" the acceptance run displayed.
 */
@Composable
internal fun ShotSummary(
    game: GameState,
    analysis: AnalysisResult? = null,
    modifier: Modifier = Modifier,
) {
    // One plan per analysed frame: recomputing on every recomposition would be wasted work and would
    // let the numbers change without a new frame.
    val result = remember(game) { ShotPlanner.from(game) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (analysis != null) {
            Text(
                text = ShotText.frameLine(analysis),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = ShotText.diagnosticsLine(result, game.playerSide),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
            )
        }

        if (!result.canShoot) {
            Text(
                text = ShotText.refusalLine(result),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            // The reason the striker was refused, in the scan's own words. "striker not found" alone
            // was the acceptance defect: it named no candidate, no radius and no failing test.
            ShotText.strikerFailureLine(game)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    fontFamily = FontFamily.Monospace,
                )
            }
            // What became of the discs this frame segmented, so a "0 coins" panel can be checked
            // against the candidates that were dropped and why.
            ShotText.candidatesLine(game)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
            // The refused discs by position: a count alone cannot say which coin was lost.
            ShotText.rejectedLines(game, limit = 6).forEach { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
            result.notes.take(2).forEach {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        val best = result.best ?: return@Column
        Text(text = "Shot plan", style = MaterialTheme.typography.labelLarge)
        ShotDiagram(game = game, plan = best)
        Text(
            text = ShotText.strikerLine(best),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = ShotText.planLine("Best", best),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        if (ShotText.warnsOpponentTarget(result)) {
            Text(
                text = "That target is an opponent coin: potting it helps them. Own-coin targets are preferred.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        result.plans.drop(1).forEachIndexed { index, plan ->
            Text(
                text = ShotText.planLine("Alt ${index + 1}", plan),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (best.queenCoverRequired) {
            Text(
                text = "Queen first: a cover coin must follow. M5 flags this; it does not enforce the rule.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "Power is an estimate (uncalibrated). Place the striker where shown and shoot yourself.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The plan as a picture, in board coordinates only. */
@Composable
private fun ShotDiagram(game: GameState, plan: ShotPlan) {
    val pockets = game.board?.detection?.pockets?.items.orEmpty().filterNotNull()
    val coins = game.objects?.objects.orEmpty().filter { it.type.isCoin }
    val queen = game.objects?.queen
    // The plan's target may be the queen, so look in both lists: the highlighted disc must be the
    // disc the plan named, whichever kind it is.
    val target = (coins + listOfNotNull(queen)).firstOrNull { it.id == plan.targetCoinId }

    Canvas(modifier = Modifier.fillMaxWidth().height(150.dp)) {
        val side = min(size.width, size.height)
        val left = (size.width - side) / 2f
        fun at(point: BoardPoint) = Offset(left + point.x.toFloat() * side, point.y.toFloat() * side)

        drawRect(color = Wood, topLeft = Offset(left, 0f), size = Size(side, side))

        pockets.forEach {
            drawCircle(color = Hole, radius = (it.radius * side).toFloat(), center = at(it.center))
        }

        coins.forEach {
            drawCircle(
                color = when (it.type) {
                    ObjectType.WHITE_COIN -> CoinLight
                    ObjectType.BLACK_COIN -> CoinDark
                    else -> CoinLight
                },
                radius = (it.radius * side).toFloat(),
                center = at(it.center),
            )
        }
        queen?.let { drawCircle(color = Queen, radius = (it.radius * side).toFloat(), center = at(it.center)) }

        // Aim line striker -> ghost, and the ghost itself; then the coin's own line into the pocket.
        drawLine(color = Aim, start = at(plan.striker), end = at(plan.contact), strokeWidth = 2.5f)
        drawCircle(
            color = Aim,
            radius = (plan.strikerRadius * side).toFloat(),
            center = at(plan.contact),
            style = Stroke(width = 1.5f),
        )
        drawCircle(color = Striker, radius = (plan.strikerRadius * side).toFloat(), center = at(plan.striker))

        target?.let {
            drawLine(color = Path, start = at(it.center), end = at(plan.pocket.center), strokeWidth = 2.5f)
            drawCircle(
                color = Path,
                radius = (it.radius * side * 1.5f).toFloat(),
                center = at(it.center),
                style = Stroke(width = 2f),
            )
        }
        drawCircle(
            color = Path,
            radius = (plan.pocket.radius * side * 1.2f).toFloat(),
            center = at(plan.pocket.center),
            style = Stroke(width = 2f),
        )
    }
}

/** Board colour for the diagram (not a measurement of the game's wood). */
private val Wood = Color(0xFF6D4C41)

/** Pocket colour. */
private val Hole = Color(0xFF120C08)

private val CoinLight = Color(0xFFF1F8E9)

private val CoinDark = Color(0xFF37474F)

private val Queen = Color(0xFFD81B60)

private val Striker = Color(0xFF7C4DFF)

private val Aim = Color(0xFF00E676)

private val Path = Color(0xFFFFD54F)
