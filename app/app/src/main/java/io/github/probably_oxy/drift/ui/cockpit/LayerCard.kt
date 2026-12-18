package io.github.probably_oxy.drift.ui.cockpit

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.probably_oxy.drift.data.Catalogue
import io.github.probably_oxy.drift.data.CustomSound
import io.github.probably_oxy.drift.data.LocalDriftAnim
import io.github.probably_oxy.drift.data.License
import io.github.probably_oxy.drift.data.Sound
import io.github.probably_oxy.drift.data.VariantKind
import io.github.probably_oxy.drift.ui.theme.DriftTheme
import io.github.probably_oxy.drift.ui.theme.JetBrainsMono
import io.github.probably_oxy.drift.ui.theme.LocalDriftColors
import java.util.Locale
import kotlin.math.floor

/**
 * Telemetry layer card (Phase 4c front + 4d info readout). Constant 138dp height
 * (more under an enlarged system font) across off / active / info — the shell
 * never resizes.
 *
 * Controlled: the parent owns which card (if any) shows its readout. [showInfo]
 * drives the front↔readout swap; [onInfo] is the toggle (the (i) opens it; tapping
 * `‹ BACK` or the readout body calls it again to return).
 *
 * @param channel  1-based catalogue index, e.g. 3 → "CH 03".
 * @param active   on AND not globally muted — drives the energised visual state.
 * @param error    on, but its audio couldn't be decoded: red border, no glow,
 *                 `DECODE ERR` in place of the volume readout, spinner stopped.
 */
@Composable
fun LayerCard(
    sound: Sound,
    channel: Int,
    on: Boolean,
    volume: Float,
    active: Boolean,
    showInfo: Boolean,
    variantId: String?,
    onToggle: () -> Unit,
    onVolume: (Float) -> Unit,
    onVariant: (String) -> Unit,
    onInfo: () -> Unit,
    modifier: Modifier = Modifier,
    /** Non-null for playable sounds: shows the trim stepper on the readout. */
    trimDb: Float? = null,
    onTrim: (Float) -> Unit = {},
    /** Non-null only for user imports: "suggest this for the catalogue" link. */
    onSuggest: (() -> Unit)? = null,
    error: Boolean = false,
) {
    val colors = LocalDriftColors.current
    val lit = active && !error
    val pulseEnabled = LocalDriftAnim.current.glowPulse
    val shape = RoundedCornerShape(7.dp)

    // Active glow pulse (3.2s); a steady glow when the pulse is disabled.
    val pulse = rememberInfiniteTransition(label = "cardPulse")
    val pulseAlpha by pulse.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(tween(3200, easing = LinearEasing), RepeatMode.Reverse),
        label = "pulseAlpha",
    )
    val glowColor = colors.greenGlow.copy(alpha = if (pulseEnabled) pulseAlpha else 0.4f)

    val borderColor = when {
        error -> colors.redLine
        active -> colors.greenBright
        else -> colors.cardLine
    }

    // Swap animation: front fades (140ms); readout wipes in left→right (stepped, 400ms).
    val frontAlpha by animateFloatAsState(
        targetValue = if (showInfo) 0f else 1f,
        animationSpec = tween(140, easing = LinearEasing),
        label = "frontAlpha",
    )
    val reveal by animateFloatAsState(
        targetValue = if (showInfo) 1f else 0f,
        animationSpec = tween(400, easing = SteppedReveal),
        label = "readoutReveal",
    )

    // A minimum height grown with the system font scale (issue #14), so the
    // front face is the same size on every card. The readout may need more: the
    // card then grows to fit all of its text while it shows, and shrinks back.
    val fontGrowth = (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
    val cardHeight = CARD_HEIGHT + CARD_FONT_GROWTH * fontGrowth
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = cardHeight)
            .animateContentSize()
            .then(if (lit) Modifier.glow(glowColor) else Modifier)
            .clip(shape)
            .background(if (lit) colors.cardBgOn else colors.cardBg)
            .border(if (active || error) 1.5.dp else 1.dp, borderColor, shape),
    ) {
        // ── Front face ──────────────────────────────────────────
        if (frontAlpha > 0f) {
            CardFront(
                sound = sound,
                volume = volume,
                active = lit,
                error = error,
                enabled = !showInfo,
                variantId = variantId,
                onToggle = onToggle,
                onVolume = onVolume,
                onVariant = onVariant,
                onInfo = onInfo,
                modifier = Modifier.matchParentSize().alpha(frontAlpha),
            )
        }
        // ── Info readout ────────────────────────────────────────
        if (reveal > 0f) {
            CardReadout(
                sound = sound,
                channel = channel,
                volume = volume,
                active = showInfo,
                enabled = showInfo,
                onBack = onInfo,
                trimDb = trimDb,
                onTrim = onTrim,
                onSuggest = onSuggest,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = cardHeight)
                    .drawWithContent { clipRect(right = size.width * reveal) { this@drawWithContent.drawContent() } },
            )
        }
    }
}

@Composable
private fun CardFront(
    sound: Sound,
    volume: Float,
    active: Boolean,
    error: Boolean,
    enabled: Boolean,
    variantId: String?,
    onToggle: () -> Unit,
    onVolume: (Float) -> Unit,
    onVariant: (String) -> Unit,
    onInfo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    val frequencies = remember(sound) { sound.variants.filter { it.kind == VariantKind.FREQUENCY } }
    Column(
        // A switch for accessibility services: "Rain, on/off" (GitHub #16).
        modifier = modifier
            .toggleable(
                value = active,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp, Alignment.CenterVertically),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LayerIcon(soundId = sound.id, active = active)
            Spacer(Modifier.width(11.dp))
            Text(
                text = sound.name,
                color = if (active) colors.greenBright else colors.greenMid,
                fontFamily = JetBrainsMono,
                fontWeight = FontWeight.Medium,
                fontSize = 12.5.sp,
                letterSpacing = 0.5.sp,
            )
            Spacer(Modifier.weight(1f))
            InfoButton(onClick = onInfo, label = "${sound.name} details")
        }

        VuMeter(value = volume, active = active, onValueChange = onVolume, label = "${sound.name} volume")

        Row(verticalAlignment = Alignment.CenterVertically) {
            AsciiSpinner(active = active, fontSize = 11.sp)
            Spacer(Modifier.width(8.dp))
            Text(
                // Can't decode: said in words, not only by the red border.
                text = if (error) "DECODE ERR" else "VOL ${(volume.coerceIn(0f, 1f) * 100).toInt()}%",
                color = when {
                    error -> colors.red
                    active -> colors.greenBright
                    else -> colors.greenFaint
                },
                fontFamily = JetBrainsMono,
                fontWeight = if (error) FontWeight.Bold else FontWeight.Normal,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
            )
            if (frequencies.isNotEmpty()) {
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    frequencies.forEach { freq ->
                        FrequencyChip(
                            label = freq.label,
                            // null = an import saved before it had variants (#17);
                            // it plays continuously, i.e. the default (BUSY).
                            selected = freq.id == (variantId ?: sound.defaultVariantId),
                            enabled = enabled,
                            onClick = { onVariant(freq.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CardReadout(
    sound: Sound,
    channel: Int,
    volume: Float,
    active: Boolean,
    enabled: Boolean,
    onBack: () -> Unit,
    trimDb: Float?,
    onTrim: (Float) -> Unit,
    onSuggest: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    val ch = channel.toString().padStart(2, '0')
    val pct = (volume.coerceIn(0f, 1f) * 100).toInt()
    // Cards without a trim row keep a blank spacer line before the description.
    val body =
        "SRC   ${sourceOf(sound)}\n" +
            "CH $ch · ${sound.type.name} · VOL $pct%\n" +
            (if (trimDb == null) "\n" else "") +
            sound.description
    val typed = rememberTypewriter(body, active, cps = 150)

    Column(
        modifier = modifier
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onBack,
            )
            .padding(horizontal = 18.dp, vertical = 10.dp),
        // Header + text at the top, the trim row at the bottom of the (min-height) card.
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "▸ ${sound.name.uppercase()}",
                    color = colors.greenBright,
                    fontFamily = JetBrainsMono,
                    fontSize = 11.sp,
                    letterSpacing = 2.sp,
                )
                BackButton(onClick = onBack)
            }
            // All of the text, never cut: the full body laid out invisibly reserves
            // its height up front, so the card grows once rather than line by line
            // as the typewriter prints.
            Box {
                Text(
                    text = body,
                    fontFamily = JetBrainsMono,
                    fontSize = 11.sp,
                    lineHeight = 15.5.sp,
                    modifier = Modifier.alpha(0f).clearAndSetSemantics {},
                )
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        text = typed.text,
                        color = colors.textDim,
                        fontFamily = JetBrainsMono,
                        fontSize = 11.sp,
                        lineHeight = 15.5.sp,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Cursor(show = !typed.done)
                }
            }
        }
        if (trimDb != null) {
            TrimRow(
                trimDb = trimDb,
                enabled = enabled,
                onTrim = onTrim,
                onSuggest = onSuggest,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/**
 * Per-sound loudness trim: − / value / + in [CustomSound.TRIM_STEP_DB] steps;
 * tapping the value resets it to 0 dB. Stored as metadata and applied at
 * playback, so it can be changed any time. Each button consumes its own tap, so
 * the rest of the readout still flips the card back.
 */
@Composable
fun TrimRow(
    trimDb: Float,
    enabled: Boolean,
    onTrim: (Float) -> Unit,
    onSuggest: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalDriftColors.current
    // Equal-height row (at least TRIM_ROW_HEIGHT, taller under a large font
    // scale); every bordered box fills it with its label centred, so all box
    // edges line up exactly regardless of each label's font size.
    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = TRIM_ROW_HEIGHT).height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("TRIM", color = colors.greenFaint, fontFamily = JetBrainsMono, fontSize = 9.5.sp, letterSpacing = 1.5.sp)
        Spacer(Modifier.width(8.dp))
        StepButton("−", "Lower trim", enabled && trimDb > CustomSound.TRIM_MIN_DB) { onTrim(trimDb - CustomSound.TRIM_STEP_DB) }
        Text(
            text = formatDb(trimDb),
            color = colors.greenBright,
            fontFamily = JetBrainsMono,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .width(62.dp)
                .clickable(
                    enabled = enabled && trimDb != 0f,
                    onClickLabel = "reset to 0 dB",
                    role = Role.Button,
                ) { onTrim(0f) }
                .clearAndSetSemantics { contentDescription = "Trim ${formatDb(trimDb)}" },
        )
        StepButton("+", "Raise trim", enabled && trimDb < CustomSound.TRIM_MAX_DB) { onTrim(trimDb + CustomSound.TRIM_STEP_DB) }
        if (onSuggest != null) {
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .border(1.dp, colors.greenFaint, RoundedCornerShape(3.dp))
                    .clickable(enabled = enabled, role = Role.Button, onClick = onSuggest)
                    .clearAndSetSemantics { contentDescription = "Suggest this sound for Drift on GitHub" }
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("SUGGEST ↗", color = colors.greenMid, fontFamily = JetBrainsMono, fontSize = 9.sp, letterSpacing = 1.sp)
            }
        }
    }
}

private val TRIM_ROW_HEIGHT = 22.dp

private val CARD_HEIGHT = 138.dp

/** Extra card height per +100% font scale (≈ the readout's font-sized content). */
private val CARD_FONT_GROWTH = 90.dp

/** At a limit the step button drops its border AND dims — never colour alone. */
@Composable
internal fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalDriftColors.current
    Box(
        modifier = Modifier
            .width(28.dp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(3.dp))
            .then(if (enabled) Modifier.border(1.dp, colors.greenLine, RoundedCornerShape(3.dp)) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (enabled) colors.greenBright else colors.greenFaint,
            fontFamily = JetBrainsMono,
            fontSize = 12.sp,
        )
    }
}

private fun formatDb(db: Float): String =
    if (db == 0f) "0.0 dB" else String.format(Locale.US, "%+.1f dB", db)

@Composable
private fun BackButton(onClick: () -> Unit) {
    val colors = LocalDriftColors.current
    Text(
        text = "‹ BACK",
        color = colors.greenMid,
        fontFamily = JetBrainsMono,
        fontSize = 9.5.sp,
        letterSpacing = 1.5.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(3.dp))
            .border(1.dp, colors.greenFaint, RoundedCornerShape(3.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .clearAndSetSemantics { contentDescription = "Back" }
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** A small tappable pill for one FREQUENCY variant (e.g. CONT / SPARSE). */
@Composable
private fun FrequencyChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalDriftColors.current
    Text(
        text = label,
        color = if (selected) colors.bg else colors.greenFaint,
        fontFamily = JetBrainsMono,
        fontSize = 8.5.sp,
        letterSpacing = 1.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(if (selected) colors.greenBright else Color.Transparent)
            .border(1.dp, if (selected) colors.greenBright else colors.greenFaint, RoundedCornerShape(3.dp))
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** SRC line = the credited author; SYN/original sounds have none, so label them as synth. */
private fun sourceOf(sound: Sound): String =
    sound.license.author ?: when (sound.license.license) {
        License.ORIGINAL -> "Synth · original"
        License.USER -> "Your import"
        else -> "—"
    }

/** Stepped (steps-16) easing for the readout's left→right clip wipe. */
private val SteppedReveal = Easing { f -> floor(f * 16f) / 16f }

@Preview(showBackground = true, backgroundColor = 0xFF060A07)
@Composable
private fun LayerCardPreview() {
    DriftTheme {
        Column(
            Modifier
                .background(LocalDriftColors.current.bg)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LayerCard(
                sound = Catalogue.byId("interstellarplasma")!!, channel = 5,
                on = true, volume = 0.4f, active = true, showInfo = false, variantId = null,
                onToggle = {}, onVolume = {}, onVariant = {}, onInfo = {},
            )
            LayerCard(
                sound = Catalogue.byId("rain")!!, channel = 2,
                on = true, volume = 0.7f, active = true, showInfo = false, variantId = null,
                onToggle = {}, onVolume = {}, onVariant = {}, onInfo = {}, error = true,
            )
            LayerCard(
                sound = Catalogue.byId("thunder")!!, channel = 1,
                on = false, volume = 0.6f, active = false, showInfo = true, variantId = "continuous",
                onToggle = {}, onVolume = {}, onVariant = {}, onInfo = {},
            )
        }
    }
}
