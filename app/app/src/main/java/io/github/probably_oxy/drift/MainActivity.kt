package io.github.probably_oxy.drift

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.probably_oxy.drift.data.ThemeAuto
import io.github.probably_oxy.drift.ui.theme.isDaytime
import io.github.probably_oxy.drift.ui.theme.minutesUntilNextSwitch
import io.github.probably_oxy.drift.ui.theme.resolveTheme
import kotlinx.coroutines.delay
import java.util.Calendar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.probably_oxy.drift.audio.AudioFiles
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalUriHandler
import io.github.probably_oxy.drift.data.Catalogue
import io.github.probably_oxy.drift.data.CustomSound
import io.github.probably_oxy.drift.data.SoundLibrary
import io.github.probably_oxy.drift.ui.SuggestSound
import io.github.probably_oxy.drift.data.PresetLibrary
import io.github.probably_oxy.drift.data.SettingsStore
import io.github.probably_oxy.drift.data.Sound
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import io.github.probably_oxy.drift.data.LocalDriftAnim
import io.github.probably_oxy.drift.ui.cockpit.LayerCard
import io.github.probably_oxy.drift.ui.cockpit.LocalEntranceStart
import io.github.probably_oxy.drift.ui.cockpit.MenuDrawer
import io.github.probably_oxy.drift.ui.cockpit.ScanlineOverlay
import io.github.probably_oxy.drift.ui.cockpit.entrance
import io.github.probably_oxy.drift.ui.theme.DriftTheme
import io.github.probably_oxy.drift.ui.theme.LocalDriftColors
import io.github.probably_oxy.drift.ui.theme.ThemePreset
import io.github.probably_oxy.drift.ui.mixer.DeleteSoundDialog
import io.github.probably_oxy.drift.ui.mixer.Header
import io.github.probably_oxy.drift.ui.mixer.ImportDialog
import io.github.probably_oxy.drift.ui.mixer.NameDialog
import io.github.probably_oxy.drift.ui.mixer.OutputPanel
import io.github.probably_oxy.drift.ui.mixer.TonePanel
import io.github.probably_oxy.drift.ui.mixer.PresetChip
import io.github.probably_oxy.drift.ui.mixer.PresetsSection
import io.github.probably_oxy.drift.ui.mixer.SectionLabel
import io.github.probably_oxy.drift.ui.mixer.SleepPanel
import io.github.probably_oxy.drift.ui.mixer.StatusPanel
import io.github.probably_oxy.drift.ui.mixer.rememberMixerController

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Fully transparent bars with light icons to start with — enableEdgeToEdge()'s
        // bare/"auto" form picks scrim darkness off the system theme, which was
        // rendering an opaque-looking bar over the app's black background. The
        // icon colour then follows the active palette (see the SideEffect below),
        // since the light DAYLIGHT theme needs dark icons.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        hideStatusBar()
        SoundLibrary.init(this)
        setContent {
            val context = LocalContext.current
            val settings = remember { SettingsStore(context) }
            // The picked theme, and the one actually shown (they differ while
            // automatic light/dark switching is on — see resolveTheme).
            val chosen = ThemePreset.entries.firstOrNull { it.name == settings.themeName }
                ?: ThemePreset.PHOSPHOR
            val nowMin by rememberMinuteOfDay(
                enabled = settings.themeAuto == ThemeAuto.SCHEDULE,
                lifecycle = lifecycle,
            )
            val systemDark = isSystemInDarkTheme()
            val isDay = isDaytime(
                auto = settings.themeAuto,
                systemDark = systemDark,
                nowMin = nowMin,
                dayStartMin = settings.dayStartMin,
                nightStartMin = settings.nightStartMin,
            )
            // A tapped theme overrides AUTO until the next switch. Drop the
            // override once the phase it was set in is over, so it can't revive.
            LaunchedEffect(isDay) {
                if (settings.themeFlipIsDay != null && settings.themeFlipIsDay != isDay) settings.clearThemeFlip()
            }
            val flipped = isDay != null && settings.themeFlipIsDay == isDay &&
                System.currentTimeMillis() < settings.themeFlipUntil
            val preset = resolveTheme(
                chosen = chosen,
                auto = settings.themeAuto,
                systemDark = systemDark,
                nowMin = nowMin,
                dayStartMin = settings.dayStartMin,
                nightStartMin = settings.nightStartMin,
                flipped = flipped,
            )
            val pickTheme: (ThemePreset) -> Unit = { picked ->
                // Under AUTO a dark pick is also the night theme; DAYLIGHT never is.
                if (isDay == null || !picked.colors.isLight) settings.updateTheme(picked.name)
                if (isDay == null || picked.colors.isLight == isDay) settings.clearThemeFlip()
                else settings.setThemeFlip(isDay, flipUntil(settings))
            }
            // Bar icons follow the palette: enableEdgeToEdge above fixes them light
            // (for the dark themes), which would vanish against DAYLIGHT's paper bg.
            val isLight = preset.colors.isLight
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightNavigationBars = isLight
                    isAppearanceLightStatusBars = isLight
                }
            }
            DriftTheme(colors = preset.colors) {
                val entranceStart = remember { SystemClock.uptimeMillis() }
                CompositionLocalProvider(
                    LocalDriftAnim provides settings.anim,
                    LocalEntranceStart provides entranceStart,
                ) {
                    RequestNotificationPermission()
                    Scaffold(
                        containerColor = LocalDriftColors.current.bg,
                        // The status bar is hidden (immersive) and the nav bar is
                        // transparent — reserving safeDrawing's default padding here
                        // left a large dead gap up top. Insets are instead applied
                        // only where content actually needs clearance (nav-bar-safe
                        // bottom padding on the scrolling list, see MixerScreen).
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        modifier = Modifier.fillMaxSize(),
                    ) { innerPadding ->
                        MixerScreen(
                            modifier = Modifier.padding(innerPadding),
                            settings = settings,
                            currentPreset = chosen,
                            shownPreset = preset,
                            onPickTheme = pickTheme,
                        )
                    }
                }
            }
        }
    }

    // Immersive cockpit: no status bar. Swiping from the top edge reveals it
    // transiently (for the clock/battery/notifications) then it re-hides —
    // re-applied on focus regain since transient reveals and system dialogs
    // can otherwise leave it stuck visible.
    private fun hideStatusBar() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }
}

/** When a theme override expires: the next scheduled switch, or for SYSTEM
 *  (whose switch can't be predicted) a day at most — it's cleared sooner, as
 *  soon as the system mode changes while the app is open. */
private fun flipUntil(settings: SettingsStore): Long {
    val now = System.currentTimeMillis()
    if (settings.themeAuto != ThemeAuto.SCHEDULE) return now + 24 * 60 * 60_000L
    val minutes = minutesUntilNextSwitch(minuteOfDayNow(), settings.dayStartMin, settings.nightStartMin)
    return now - now % 60_000L + minutes * 60_000L
}

/**
 * The current minute of the day (0–1439), refreshed every 30s while [enabled] —
 * and immediately each time the app returns to the foreground, since a delay
 * that started before the phone slept can fire hours late.
 */
@Composable
private fun rememberMinuteOfDay(enabled: Boolean, lifecycle: Lifecycle): State<Int> =
    produceState(initialValue = minuteOfDayNow(), enabled, lifecycle) {
        if (!enabled) return@produceState
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = minuteOfDayNow()
                delay(30_000)
            }
        }
    }

private fun minuteOfDayNow(): Int =
    Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

/**
 * On Android 13+ the media notification only shows if the user grants
 * POST_NOTIFICATIONS. Playback works regardless; without it you just lose
 * the lock-screen controls. We ask once on first composition.
 */
@Composable
fun RequestNotificationPermission() {
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* result ignored: the notification simply won't appear if denied */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

/**
 * The cockpit mixer screen. Each catalogue sound is a Telemetry layer card; tapping a
 * playable card toggles it into the mix via a custom session command. Active state is
 * signalled on multiple channels at once (border, amber title, VU, spinner) so it
 * never depends on colour alone.
 */
@Composable
fun MixerScreen(
    modifier: Modifier = Modifier,
    settings: SettingsStore,
    currentPreset: ThemePreset,
    shownPreset: ThemePreset,
    onPickTheme: (ThemePreset) -> Unit,
) {
    val context = LocalContext.current
    val sounds = remember { Catalogue.sounds }
    // The mix's state and every command to the playback service.
    val mixer = rememberMixerController()

    var showSaveDialog by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    // Which layer card (if any) is showing its terminal readout — at most one.
    var flippedLayerId by remember { mutableStateOf<String?>(null) }

    // User imports (MY SOUNDS). Picked files wait in pendingImport while the
    // name/auto-split dialog is open; the copy itself runs in SoundLibrary.
    val customSounds by SoundLibrary.custom.collectAsState()
    val builtInTrims by SoundLibrary.trims.collectAsState()
    val uriHandler = LocalUriHandler.current
    var pendingImport by remember { mutableStateOf<List<Uri>?>(null) }
    var importing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CustomSound?>(null) }
    var deleting by remember { mutableStateOf<CustomSound?>(null) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> if (uris.isNotEmpty()) pendingImport = uris }

    // ── MY SOUNDS ────────────────────────────────────────────────────────────

    fun startImport() {
        menuOpen = false
        // application/ogg too: some pickers don't class .ogg as audio/*.
        runCatching { importLauncher.launch(arrayOf("audio/*", "application/ogg")) }
    }

    fun runImport(uris: List<Uri>, name: String, autoSplit: Boolean) {
        importing = true
        SoundLibrary.import(uris, name, autoSplit) { result ->
            importing = false
            val message = when (result) {
                is SoundLibrary.ImportResult.Success -> "Imported \"${result.sound.name}\""
                is SoundLibrary.ImportResult.Failure -> result.message
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    fun deleteCustom(sound: CustomSound) {
        mixer.deleteCustom(sound)
        if (flippedLayerId == sound.id) flippedLayerId = null
    }

    fun suggest(soundName: String? = null) {
        runCatching { uriHandler.openUri(SuggestSound.url(soundName)) }
            .onFailure { Toast.makeText(context, "No browser available to open GitHub", Toast.LENGTH_LONG).show() }
    }

    /** One mixer card. Every playable sound gets a trim row on its readout;
     *  [custom] non-null = a user import (also adds SUGGEST). */
    @Composable
    fun SoundCard(sound: Sound, channel: Int, entranceDelay: Int, custom: CustomSound? = null) {
        val playable = AudioFiles.isPlayable(sound)
        val on = sound.id in mixer.activeIds
        LayerCard(
            sound = sound,
            channel = channel,
            on = on,
            volume = mixer.volumeOf(sound),
            active = on && mixer.playingNow,
            error = on && sound.id in mixer.failedIds,
            showInfo = flippedLayerId == sound.id,
            variantId = mixer.variantOf(sound),
            onToggle = { if (playable) mixer.toggle(sound) },
            onVolume = { if (playable) mixer.adjustVolume(sound, it) },
            onVariant = { if (playable) mixer.setVariant(sound, it) },
            onInfo = { flippedLayerId = if (flippedLayerId == sound.id) null else sound.id },
            // Entrance stagger; SYN sounds (no audio yet) shown dimmed and inert.
            modifier = Modifier
                .entrance(entranceDelay)
                .alpha(if (playable) 1f else 0.5f),
            trimDb = if (playable) custom?.trimDb ?: builtInTrims[sound.id] ?: 0f else null,
            onTrim = { db -> mixer.setTrim(sound.id, db) },
            onSuggest = custom?.let { c -> { suggest(c.name) } },
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
      Column(modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp)) {
        Header(onMenu = { menuOpen = true })
        Spacer(Modifier.height(8.dp))
        StatusPanel(
            layerCount = mixer.activeIds.size,
            playing = mixer.playingNow,
            muted = mixer.muted,
            allFailed = mixer.activeIds.isNotEmpty() && mixer.activeIds.all { it in mixer.failedIds },
            enabled = mixer.connected && mixer.activeIds.isNotEmpty(),
            onMute = { mixer.toggleMute() },
            onStop = { mixer.stopAll() },
            modifier = Modifier.entrance(0),
        )
        Spacer(Modifier.height(18.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            // The nav bar is transparent/overlaid, not reserved — give only the
            // scrolling content enough bottom clearance to not end up under it.
            contentPadding = WindowInsets.navigationBars.asPaddingValues(),
        ) {
            item {
                SleepPanel(
                    endsAt = mixer.timerEndsAt,
                    enabled = mixer.connected && (mixer.activeIds.isNotEmpty() || mixer.timerRunning),
                    onPick = { mixer.setTimer(it) },
                    onCancel = { mixer.cancelTimer() },
                    modifier = Modifier.entrance(45),
                )
            }
            item {
                OutputPanel(
                    selected = mixer.outputMode,
                    onSelect = { mixer.setOutput(it) },
                    modifier = Modifier.entrance(90),
                )
            }
            item {
                TonePanel(
                    mode = mixer.outputMode,
                    eq = mixer.eq,
                    edited = mixer.eqEdited,
                    onBand = { band, db -> mixer.setEqBand(band, db) },
                    onReset = { mixer.resetEq() },
                    modifier = Modifier.entrance(105),
                )
            }
            item { SectionLabel("SOUNDSCAPE", modifier = Modifier.entrance(120)) }
            itemsIndexed(sounds, key = { _, s -> s.id }) { index, sound ->
                SoundCard(sound = sound, channel = index + 1, entranceDelay = 150 + minOf(index, 8) * 35)
            }
            item { SectionLabel("MY SOUNDS", modifier = Modifier.entrance(155)) }
            itemsIndexed(customSounds, key = { _, s -> s.id }) { index, custom ->
                SoundCard(
                    sound = custom.toSound(),
                    channel = sounds.size + index + 1,
                    entranceDelay = 155,
                    custom = custom,
                )
            }
            item {
                PresetChip(
                    label = if (importing) "IMPORTING…" else "+ IMPORT YOUR OWN SOUND",
                    enabled = !importing,
                    onClick = { startImport() },
                    modifier = Modifier.fillMaxWidth().entrance(158),
                    accent = true,
                )
            }
            item { SectionLabel("PRESETS", modifier = Modifier.entrance(160)) }
            item {
                PresetsSection(
                    builtIn = PresetLibrary.builtIn,
                    userPresets = mixer.userPresets,
                    enabled = mixer.connected,
                    canSave = mixer.connected && mixer.activeIds.isNotEmpty(),
                    onApply = { mixer.applyPreset(it) },
                    onSaveClick = { showSaveDialog = true },
                    onDelete = { mixer.deletePreset(it) },
                    modifier = Modifier.entrance(185),
                )
            }
            item { Spacer(Modifier.height(10.dp)) }
        }

        Spacer(Modifier.height(8.dp))
      }

      // Subtle CRT scanlines + sweep, above content but below the drawer.
      ScanlineOverlay()

      // Left slide-in menu drawer (theme / about / credits / settings).
      MenuDrawer(
          open = menuOpen,
          currentPreset = currentPreset,
          shownPreset = shownPreset,
          settings = settings,
          onSelectPreset = onPickTheme,
          onClose = { menuOpen = false },
          customSounds = customSounds,
          onImport = { startImport() },
          onTrim = { sound, db -> mixer.setTrim(sound.id, db) },
          onRename = { renaming = it },
          onDelete = { deleting = it },
          onSuggest = { suggest() },
      )
    }

    if (showSaveDialog) {
        NameDialog(
            title = "SAVE MIX",
            placeholder = "Preset name",
            confirmLabel = "SAVE",
            onConfirm = { name ->
                mixer.saveCurrentMix(name)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false },
        )
    }

    pendingImport?.let { uris ->
        ImportDialog(
            defaultName = remember(uris) {
                SoundLibrary.displayNameOf(uris.first())?.substringBeforeLast('.').orEmpty()
            },
            fileCount = uris.size,
            onConfirm = { name, autoSplit ->
                pendingImport = null
                runImport(uris, name, autoSplit)
            },
            onDismiss = { pendingImport = null },
        )
    }

    renaming?.let { sound ->
        NameDialog(
            title = "RENAME SOUND",
            placeholder = "Sound name",
            confirmLabel = "RENAME",
            initial = sound.name,
            onConfirm = { name ->
                SoundLibrary.rename(sound.id, name)
                renaming = null
            },
            onDismiss = { renaming = null },
        )
    }

    deleting?.let { sound ->
        DeleteSoundDialog(
            name = sound.name,
            onConfirm = {
                deleteCustom(sound)
                deleting = null
            },
            onDismiss = { deleting = null },
        )
    }
}
