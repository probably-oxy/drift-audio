package io.github.probably_oxy.drift.ui.mixer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.probably_oxy.drift.data.EqBand
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.ui.cockpit.StepButton
import io.github.probably_oxy.drift.ui.theme.JetBrainsMono
import io.github.probably_oxy.drift.ui.theme.LocalDriftColors
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The master EQ, inside the OUTPUT panel (MIXER_V2_PLAN.md Part B): small by
 * default — one line reading out the selected mode's curve — with the band
 * controls behind TUNE. Set it up for sleep and stop touching it.
 *
 * State is never colour alone: an edited curve says `EDITED`, the meter's
 * value is also printed, and a step button at its limit drops its border.
 */
@Composable
internal fun ToneSummary(
    eq: EqCurve,
    edited: Boolean,
    open: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .heightIn(min = 26.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("TONE", color = colors.greenFaint, fontFamily = JetBrainsMono, fontSize = 9.5.sp, letterSpacing = 1.5.sp)
        Spacer(Modifier.width(10.dp))
        Text(
            text = EqBand.entries.joinToString("  ") { "${it.label} ${fmtDb(eq[it])}" },
            color = colors.greenMid,
            fontFamily = JetBrainsMono,
            fontSize = 10.sp,
            letterSpacing = 0.5.sp,
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics {
                    contentDescription = "Tone: " +
                        EqBand.entries.joinToString(", ") { "${it.spoken} ${spokenDb(eq[it])}" } +
                        if (edited) ", edited" else ""
                },
        )
        if (edited) {
            Text(
                "EDITED",
                color = colors.greenBright,
                fontFamily = JetBrainsMono,
                fontSize = 8.5.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(end = 8.dp).clearAndSetSemantics {},
            )
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clip(RoundedCornerShape(3.dp))
                .border(1.dp, if (open) colors.greenBright else colors.greenLine, RoundedCornerShape(3.dp))
                .clickable(role = Role.Button, onClickLabel = if (open) "close tone controls" else "open tone controls", onClick = onToggle)
                .clearAndSetSemantics {
                    contentDescription = "Tone controls"
                    stateDescription = if (open) "open" else "closed"
                }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (open) "DONE ▴" else "TUNE ▾",
                color = colors.greenBright,
                fontFamily = JetBrainsMono,
                fontSize = 9.5.sp,
                letterSpacing = 1.sp,
            )
        }
    }
}

@Composable
internal fun ToneDetail(
    open: Boolean,
    mode: OutputMode,
    eq: EqCurve,
    edited: Boolean,
    onBand: (EqBand, Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    AnimatedVisibility(
        visible = open,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
        modifier = modifier,
    ) {
        Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.cardLine))
            EqBand.entries.forEach { band -> BandRow(band, eq[band], onBand) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp).heightIn(min = 26.dp).height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    // Only when a band is boosted: say how much the whole mix is turned
                    // down to make room (EqCurve.preGainDb), so a quieter mix isn't a mystery.
                    text = if (eq.preGainDb < 0f) {
                        "▸ ${mode.label} curve · whole mix ${eq.preGainDb.toInt()} dB to make room for boosts"
                    } else {
                        "▸ ${mode.label} curve"
                    },
                    color = colors.textDim,
                    fontFamily = JetBrainsMono,
                    fontSize = 9.5.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                // Disabled = no border and dimmed text (not colour alone).
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .then(if (edited) Modifier.border(1.dp, colors.greenLine, RoundedCornerShape(3.dp)) else Modifier)
                        .clickable(enabled = edited, role = Role.Button, onClick = onReset)
                        .clearAndSetSemantics { contentDescription = "Reset ${mode.label.lowercase()} tone" }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "RESET",
                        color = if (edited) colors.greenBright else colors.greenFaint,
                        fontFamily = JetBrainsMono,
                        fontSize = 9.5.sp,
                        letterSpacing = 1.sp,
                    )
                }
            }
        }
    }
}

/** LO  [−] +4 dB [+]  ▮▮▮▮|▮▮ — tap the value for 0 dB. */
@Composable
private fun BandRow(band: EqBand, db: Float, onBand: (EqBand, Float) -> Unit) {
    val colors = LocalDriftColors.current
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp).height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            band.label,
            color = colors.greenMid,
            fontFamily = JetBrainsMono,
            fontSize = 10.sp,
            letterSpacing = 1.sp,
            modifier = Modifier.widthIn(min = 34.dp).clearAndSetSemantics {},
        )
        StepButton("−", "${band.spoken} down", db > EqCurve.MIN_DB) { onBand(band, db - EqCurve.STEP_DB) }
        Text(
            text = fmtDb(db) + " dB",
            color = colors.greenBright,
            fontFamily = JetBrainsMono,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .widthIn(min = 58.dp)
                .clickable(enabled = db != 0f, onClickLabel = "set to 0 dB", role = Role.Button) { onBand(band, 0f) }
                .clearAndSetSemantics { contentDescription = "${band.spoken} ${spokenDb(db)}" },
        )
        StepButton("+", "${band.spoken} up", db < EqCurve.MAX_DB) { onBand(band, db + EqCurve.STEP_DB) }
        Spacer(Modifier.width(10.dp))
        DbMeter(db, Modifier.weight(1f).height(10.dp))
    }
}

/**
 * One cell per dB from [EqCurve.MIN_DB] to [EqCurve.MAX_DB]; the cells between
 * 0 and the value are lit, either side of a zero tick. Decorative — the value
 * is printed and spoken beside it.
 */
@Composable
private fun DbMeter(db: Float, modifier: Modifier = Modifier) {
    val colors = LocalDriftColors.current
    val cells = (EqCurve.MAX_DB - EqCurve.MIN_DB).roundToInt()
    val zero = (-EqCurve.MIN_DB).roundToInt() // cells left of the zero tick
    val value = db.roundToInt()
    Canvas(modifier.clearAndSetSemantics {}) {
        val gap = 2.dp.toPx()
        val tick = 2.dp.toPx()
        val cellW = (size.width - tick - gap * (cells + 1)) / cells
        for (i in 0 until cells) {
            val dbAt = i - zero // the cell spans [dbAt, dbAt + 1)
            val lit = if (value >= 0) dbAt in 0 until value else dbAt in value until 0
            val x = gap + i * (cellW + gap) + if (i >= zero) tick + gap else 0f
            drawRect(
                color = if (lit) colors.greenBright else colors.vuOff,
                topLeft = Offset(x, if (lit) 0f else size.height * 0.25f),
                size = Size(cellW, if (lit) size.height else size.height * 0.5f),
            )
        }
        val zx = gap + zero * (cellW + gap)
        drawRect(colors.greenDim, topLeft = Offset(zx, 0f), size = Size(tick, size.height))
    }
}

private fun fmtDb(db: Float): String {
    val v = db.roundToInt()
    return if (v == 0) "0" else String.format(Locale.US, "%+d", v)
}

private fun spokenDb(db: Float): String {
    val v = db.roundToInt()
    return when {
        v == 0 -> "0 decibels"
        v > 0 -> "plus $v decibels"
        else -> "minus ${-v} decibels"
    }
}
