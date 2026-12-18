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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.verticalDrag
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.probably_oxy.drift.data.EqBand
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.ui.cockpit.InfoButton
import io.github.probably_oxy.drift.ui.cockpit.InfoStrip
import io.github.probably_oxy.drift.ui.theme.JetBrainsMono
import io.github.probably_oxy.drift.ui.theme.LocalDriftColors
import io.github.probably_oxy.drift.ui.theme.ShareTechMono
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The master EQ as its own TONE panel under OUTPUT (MIXER_V2_PLAN.md Part B).
 * Collapsed: one line with the mode, a tiny picture of the curve and EDITED.
 * Open: three vertical segmented faders (LO / MID / HI), drag or tap to set,
 * tap a value for 0 dB. Set it up for sleep and stop touching it.
 *
 * The curve belongs to the selected output mode; each mode keeps its own.
 * State is never colour alone: EDITED is a word, every value is printed, and
 * each fader is a slider to TalkBack (1 dB steps).
 */
@Composable
internal fun TonePanel(
    mode: OutputMode,
    eq: EqCurve,
    edited: Boolean,
    onBand: (EqBand, Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    var open by rememberSaveable { mutableStateOf(false) }
    var infoOpen by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(colors.cardBg)
            .border(1.dp, colors.cardLine, RoundedCornerShape(9.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The whole header (not just a small button) opens and closes the panel.
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (open) "close tone controls" else "open tone controls",
                        onClick = { open = !open },
                    )
                    .clearAndSetSemantics {
                        contentDescription = "Tone, ${mode.label.lowercase()} curve: " +
                            EqBand.entries.joinToString(", ") { "${it.spoken} ${spokenDb(eq[it])}" } +
                            if (edited) ", edited" else ""
                        stateDescription = if (open) "expanded" else "collapsed"
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("TONE", color = colors.greenDim, fontFamily = ShareTechMono, fontSize = 13.sp, letterSpacing = 4.sp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "· ${mode.label}",
                    color = colors.greenMid,
                    fontFamily = JetBrainsMono,
                    fontSize = 11.sp,
                    letterSpacing = 1.sp,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                if (edited) {
                    Text("EDITED", color = colors.greenBright, fontFamily = JetBrainsMono, fontSize = 10.sp, letterSpacing = 1.sp)
                    Spacer(Modifier.width(10.dp))
                }
                if (!open) {
                    MiniCurve(eq, Modifier.size(width = 34.dp, height = 26.dp))
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    if (open) "▴" else "▾",
                    color = colors.greenBright,
                    fontFamily = JetBrainsMono,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.width(8.dp))
            }
            InfoButton(onClick = { infoOpen = !infoOpen }, label = "About tone")
        }

        AnimatedVisibility(
            visible = open,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(Modifier.padding(top = 12.dp)) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.cardLine))
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.Top) {
                    DbScale(Modifier.height(FADER_HEIGHT))
                    EqBand.entries.forEach { band ->
                        BandColumn(band, eq[band], onBand, Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Disabled = no border and dimmed text (not colour alone).
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(4.dp))
                            .then(if (edited) Modifier.border(1.dp, colors.greenLine, RoundedCornerShape(4.dp)) else Modifier)
                            .clickable(enabled = edited, role = Role.Button, onClick = onReset)
                            .clearAndSetSemantics { contentDescription = "Reset ${mode.label.lowercase()} tone" }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "RESET",
                            color = if (edited) colors.greenBright else colors.greenFaint,
                            fontFamily = JetBrainsMono,
                            fontSize = 11.sp,
                            letterSpacing = 1.sp,
                        )
                    }
                }
            }
        }
        // Below the controls, like the other panels' (i) text.
        InfoStrip(open = infoOpen, text = toneInfo(eq))
    }
}

/** The (i) text: what each band does, how to use the faders and, when a band is
 *  boosted, how far the whole mix is turned down to make room (EqCurve.preGainDb). */
private fun toneInfo(eq: EqCurve): String =
    TONE_INFO + "\nBoosting a band turns the whole mix down to match, so it never distorts" +
        if (eq.preGainDb < 0f) " (now ${fmtDb(eq.preGainDb)} dB)." else "."

private val FADER_HEIGHT = 168.dp
private val FADER_WIDTH = 26.dp
private val HANDLE_REACH = 24.dp

private const val TONE_INFO =
    "▸ LO 150 Hz · rumble, warmth\n" +
        "▸ MID 1 kHz · body, voices\n" +
        "▸ HI 6 kHz · hiss, air\n" +
        "Tap a fader to jump, drag its bright handle to fine-tune, tap a value for 0. " +
        "Each output mode keeps its own curve."

/** One band: the fader, then its name, value (tap for 0 dB) and frequency. */
@Composable
private fun BandColumn(band: EqBand, db: Float, onBand: (EqBand, Float) -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalDriftColors.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Fader(band, db, onChange = { onBand(band, it) }, modifier = Modifier.fillMaxWidth().height(FADER_HEIGHT))
        Spacer(Modifier.height(10.dp))
        Text(band.label, color = colors.greenMid, fontFamily = JetBrainsMono, fontSize = 12.sp, letterSpacing = 1.sp)
        Text(
            text = fmtDb(db),
            color = colors.greenBright,
            fontFamily = JetBrainsMono,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .widthIn(min = 52.dp)
                .clip(RoundedCornerShape(4.dp))
                .clickable(enabled = db != 0f, onClickLabel = "set ${band.spoken.lowercase()} to 0 dB", role = Role.Button) { onBand(band, 0f) }
                .padding(vertical = 4.dp),
        )
        Text(bandHz(band), color = colors.textDim, fontFamily = JetBrainsMono, fontSize = 10.sp)
    }
}

/**
 * A vertical segmented fader: one cell per dB from [EqCurve.MAX_DB] (top) to
 * [EqCurve.MIN_DB] (bottom) around a zero line; the cells between 0 and the
 * value are lit, and a bright cap marks the value. Tap anywhere in the column
 * to jump; drag only from the cap (a [HANDLE_REACH] band either side of it),
 * so a swipe that starts elsewhere scrolls the page instead of retuning.
 * Each new dB gives a light haptic tick.
 */
@Composable
private fun Fader(band: EqBand, db: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalDriftColors.current
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(db)
    val emit by rememberUpdatedState(onChange)
    val heightPx = with(LocalDensity.current) { FADER_HEIGHT.toPx() }
    val reachPx = with(LocalDensity.current) { HANDLE_REACH.toPx() }

    fun dbAt(y: Float): Float {
        val raw = EqCurve.MAX_DB - (y / heightPx) * (EqCurve.MAX_DB - EqCurve.MIN_DB)
        return (raw / EqCurve.STEP_DB).roundToInt() * EqCurve.STEP_DB
    }
    fun set(y: Float) {
        val v = dbAt(y).coerceIn(EqCurve.MIN_DB, EqCurve.MAX_DB)
        if (v != current) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            emit(v)
        }
    }

    Box(
        modifier
            .semantics {
                contentDescription = "${band.spoken}, ${bandHz(band)}"
                stateDescription = spokenDb(db)
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = db,
                    range = EqCurve.MIN_DB..EqCurve.MAX_DB,
                    steps = ((EqCurve.MAX_DB - EqCurve.MIN_DB) / EqCurve.STEP_DB).roundToInt() - 1,
                )
                setProgress { target ->
                    emit(((target / EqCurve.STEP_DB).roundToInt() * EqCurve.STEP_DB).coerceIn(EqCurve.MIN_DB, EqCurve.MAX_DB))
                    true
                }
            }
            .pointerInput(Unit) { detectTapGestures { set(it.y) } }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val capY = (EqCurve.MAX_DB - current) / (EqCurve.MAX_DB - EqCurve.MIN_DB) * heightPx
                    if (kotlin.math.abs(down.position.y - capY) > reachPx) return@awaitEachGesture // let the list scroll
                    val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                    set(start.position.y)
                    verticalDrag(start.id) { change ->
                        change.consume()
                        set(change.position.y)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.width(FADER_WIDTH).fillMaxHeight()) {
            val cells = ((EqCurve.MAX_DB - EqCurve.MIN_DB) / EqCurve.STEP_DB).roundToInt()
            val gap = 2.dp.toPx()
            val cellH = (size.height - gap * (cells - 1)) / cells
            val value = db.roundToInt()
            val inset = 4.dp.toPx() // unlit cells are narrower, so the lit run stands out
            fun cellTop(i: Int) = i * (cellH + gap)
            for (i in 0 until cells) {
                val cellDb = EqCurve.MAX_DB.roundToInt() - 1 - i // cell i spans [cellDb, cellDb + 1)
                val lit = if (value >= 0) cellDb in 0 until value else cellDb in value until 0
                drawRect(
                    color = if (lit) colors.greenBright else colors.vuOff,
                    topLeft = Offset(if (lit) 0f else inset, cellTop(i)),
                    size = Size(if (lit) size.width else size.width - 2 * inset, cellH),
                )
            }
            // Zero line: between the [0,1) and [-1,0) cells, wider than the fader.
            val zeroIndex = EqCurve.MAX_DB.roundToInt() // first cell below zero
            val zeroY = cellTop(zeroIndex) - gap / 2
            val tick = 2.dp.toPx()
            drawRect(colors.greenDim, topLeft = Offset(-6.dp.toPx(), zeroY - tick / 2), size = Size(size.width + 12.dp.toPx(), tick))
            // Cap at the value's edge: the fader's "handle".
            val capY = cellTop(zeroIndex - value) - gap / 2
            val capH = 4.dp.toPx()
            drawRect(
                colors.greenBright,
                topLeft = Offset(-8.dp.toPx(), (capY - capH / 2).coerceIn(0f, size.height - capH)),
                size = Size(size.width + 16.dp.toPx(), capH),
            )
        }
    }
}

/** +6 / 0 / −12 beside the faders, lined up with their cells. Decorative. */
@Composable
private fun DbScale(modifier: Modifier = Modifier) {
    val colors = LocalDriftColors.current
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = colors.textDim, fontFamily = JetBrainsMono, fontSize = 10.sp)
    val labels = listOf(EqCurve.MAX_DB, 0f, EqCurve.MIN_DB).map { it to measurer.measure(fmtDb(it), style) }
    val widthPx = labels.maxOf { it.second.size.width }
    val width = with(LocalDensity.current) { widthPx.toDp() } + 4.dp
    Canvas(modifier.width(width).clearAndSetSemantics {}) {
        val cells = ((EqCurve.MAX_DB - EqCurve.MIN_DB) / EqCurve.STEP_DB).roundToInt()
        val gap = 2.dp.toPx()
        val cellH = (size.height - gap * (cells - 1)) / cells
        labels.forEach { (v, layout) ->
            // The y of the boundary at v dB, as drawn by Fader.
            val i = (EqCurve.MAX_DB - v).roundToInt()
            val y = (i * (cellH + gap) - gap / 2).coerceIn(0f, size.height)
            val top = (y - layout.size.height / 2f).coerceIn(0f, size.height - layout.size.height)
            drawText(layout, topLeft = Offset(size.width - 4.dp.toPx() - layout.size.width, top))
        }
    }
}

/**
 * Three small bars from a mid zero line: the curve's shape at a glance in the
 * collapsed header. Exaggerated (full height at ±[EqCurve.MAX_DB]) so a few dB
 * still shows; the exact values are in the panel and the spoken description.
 */
@Composable
private fun MiniCurve(eq: EqCurve, modifier: Modifier = Modifier) {
    val colors = LocalDriftColors.current
    Canvas(modifier.clearAndSetSemantics {}) {
        val zeroY = size.height / 2
        val barW = 6.dp.toPx()
        val slot = size.width / 3
        drawRect(colors.greenDim, topLeft = Offset(0f, zeroY - 0.5.dp.toPx()), size = Size(size.width, 1.dp.toPx()))
        EqBand.entries.forEachIndexed { i, band ->
            val v = eq[band]
            val h = zeroY * (kotlin.math.abs(v) / EqCurve.MAX_DB).coerceAtMost(1f)
            val x = slot * i + (slot - barW) / 2
            if (v == 0f) {
                drawRect(colors.greenMid, topLeft = Offset(x, zeroY - 1.dp.toPx()), size = Size(barW, 2.dp.toPx()))
            } else {
                drawRect(colors.greenBright, topLeft = Offset(x, if (v > 0) zeroY - h else zeroY), size = Size(barW, h))
            }
        }
    }
}

private fun bandHz(band: EqBand): String {
    val hz = when (band) {
        EqBand.LOW -> EqCurve.LOW_HZ
        EqBand.MID -> EqCurve.MID_HZ
        EqBand.HIGH -> EqCurve.HIGH_HZ
    }
    return if (hz >= 1000f) "${fmtNum(hz / 1000f)} kHz" else "${fmtNum(hz)} Hz"
}

private fun fmtNum(v: Float): String =
    if (v == v.roundToInt().toFloat()) v.roundToInt().toString() else String.format(Locale.US, "%.1f", v)

private fun fmtDb(db: Float): String {
    val v = db.roundToInt()
    return if (v == 0) "0" else String.format(Locale.US, "%+d", v).replace('-', '−')
}

private fun spokenDb(db: Float): String {
    val v = db.roundToInt()
    return when {
        v == 0 -> "0 decibels"
        v > 0 -> "plus $v decibels"
        else -> "minus ${-v} decibels"
    }
}
