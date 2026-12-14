package io.github.probably_oxy.drift.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.edit
import io.github.probably_oxy.drift.audio.pcm.PcmStreamDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Every sound the app can play: the built-in [Catalogue] plus the user's own
 * imports. Imports live in filesDir/custom/<folder>/ with their metadata in
 * custom_sounds.json. A process-wide singleton because the Activity and the
 * PlaybackService (same process) must see the same list — both call [init].
 *
 * All mutation happens on the main thread; file copying runs on [scope], which
 * outlives the Activity so a rotation mid-import can't leave a half-copied sound.
 */
object SoundLibrary {

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _custom = MutableStateFlow<List<CustomSound>>(emptyList())

    /** The user's imports, in import order. */
    val custom: StateFlow<List<CustomSound>> = _custom.asStateFlow()

    private val _trims = MutableStateFlow<Map<String, Float>>(emptyMap())

    /** The user's trim (dB) for built-in sounds, by id; absent = 0 dB. Imports
     *  keep theirs on [CustomSound.trimDb] instead. */
    val trims: StateFlow<Map<String, Float>> = _trims.asStateFlow()

    private val rootDir: File get() = File(appContext.filesDir, "custom")
    private val indexFile: File get() = File(appContext.filesDir, "custom_sounds.json")
    private val trimsFile: File get() = File(appContext.filesDir, "sound_trims.json")

    /** Idempotent; call from every entry point (Activity and service). */
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        _custom.value = load()
        _trims.value = loadTrims()
    }

    /** Bump when a built-in is re-encoded louder/quieter, and list its id under
     *  the new version in [RESET_TRIMS]: a trim the user set against the old
     *  file would otherwise stack on the new level. */
    private const val TRIMS_VERSION = 1

    /** Built-ins whose saved trim is dropped once, keyed by the [TRIMS_VERSION]
     *  that changed their shipped loudness. */
    internal val RESET_TRIMS: Map<Int, Set<String>> = mapOf(
        1 to setOf("marswind", "lifesupport"), // 2026-12-01 re-encode, GitHub #10
    )

    /** [trims] minus every id re-levelled after [fromVersion]. */
    internal fun migrateTrims(trims: Map<String, Float>, fromVersion: Int): Map<String, Float> =
        trims - RESET_TRIMS.filterKeys { it > fromVersion }.values.flatten().toSet()

    /** A built-in's [Sound.gainTrim] already includes the user's trim on top of
     *  the catalogue's own loudness correction, so playback needs no extra step. */
    fun byId(id: String): Sound? =
        Catalogue.byId(id)?.let { it.copy(gainTrim = it.gainTrim * dbToGain(trimDbOf(id))) }
            ?: customById(id)?.toSound()

    /** The user's trim for any sound, built-in or imported; 0 = as shipped. */
    fun trimDbOf(id: String): Float = customById(id)?.trimDb ?: _trims.value[id] ?: 0f

    fun customById(id: String): CustomSound? = _custom.value.find { it.id == id }

    fun fileFor(sound: CustomSound, fileName: String): File = File(File(rootDir, sound.folder), fileName)

    // ── Editing ─────────────────────────────────────────────────────────────

    fun rename(id: String, name: String) =
        update(id) { it.copy(name = name.trim().ifBlank { it.name }) }

    fun setTrim(id: String, trimDb: Float) {
        val db = trimDb.coerceIn(CustomSound.TRIM_MIN_DB, CustomSound.TRIM_MAX_DB)
        when {
            customById(id) != null -> update(id) { it.copy(trimDb = db) }
            Catalogue.byId(id) != null -> {
                _trims.value = if (db == 0f) _trims.value - id else _trims.value + (id to db)
                runCatching { trimsFile.writeText(PresetStore.DriftJson.encodeToString(_trims.value)) }
            }
        }
    }

    fun delete(id: String) {
        val sound = customById(id) ?: return
        _custom.value = _custom.value - sound
        save()
        // A playing layer may still be reading the file; on Linux an unlinked
        // file stays readable until closed, so deleting under it is safe.
        scope.launch(Dispatchers.IO) { File(rootDir, sound.folder).deleteRecursively() }
    }

    private fun update(id: String, change: (CustomSound) -> CustomSound) {
        _custom.value = _custom.value.map { if (it.id == id) change(it) else it }
        save()
    }

    // ── Import ──────────────────────────────────────────────────────────────

    /** Outcome reported back to the UI once an import finishes. */
    sealed interface ImportResult {
        data class Success(val sound: CustomSound) : ImportResult
        data class Failure(val message: String) : ImportResult
    }

    /** Best-effort file name for a picked document, e.g. "rain.ogg". */
    fun displayNameOf(uri: Uri): String? =
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()

    /**
     * Copy [uris] into private storage as one new sound named [name]. Each file
     * is one segment, or — when [autoSplit] is on and the file is long enough —
     * several windows of it, so the layer crossfades between parts of a long
     * recording instead of looping the whole thing with an audible seam.
     */
    fun import(uris: List<Uri>, name: String, autoSplit: Boolean, onDone: (ImportResult) -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { copyAndAnalyse(uris, name, autoSplit) }
            if (result is ImportResult.Success) {
                _custom.value = _custom.value + result.sound
                save()
            }
            onDone(result)
        }
    }

    private fun copyAndAnalyse(uris: List<Uri>, name: String, autoSplit: Boolean): ImportResult {
        val folder = UUID.randomUUID().toString()
        val dir = File(rootDir, folder)
        try {
            dir.mkdirs()
            val segments = mutableListOf<CustomSegment>()
            uris.forEachIndexed { i, uri ->
                val fileName = "src_$i${extensionOf(uri)}"
                val dest = File(dir, fileName)
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: return fail(dir, "Couldn't open file ${i + 1}")
                input.use { inp -> dest.outputStream().use { out -> copyCapped(inp, out, MAX_FILE_BYTES) } }
                    ?: return fail(dir, "File ${i + 1} is over 200 MB")
                val probe = probe(dest) ?: return fail(dir, "File ${i + 1} isn't a playable audio file")
                if (!decodes(dest)) return fail(dir, "File ${i + 1}: this phone can't decode its audio format")
                segments += CustomSound.split(fileName, probe.durationMs, autoSplit)
            }
            if (segments.isEmpty()) return fail(dir, "No files selected")
            val sound = CustomSound(
                id = CustomSound.ID_PREFIX + folder,
                name = name.trim().ifBlank { "My sound" },
                folder = folder,
                segments = segments,
            )
            return ImportResult.Success(sound)
        } catch (e: Exception) {
            Log.e("Drift", "Import failed", e)
            return fail(dir, "Import failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun fail(dir: File, message: String): ImportResult {
        dir.deleteRecursively()
        return ImportResult.Failure(message)
    }

    private class Probe(val durationMs: Long?)

    /**
     * Null = not audio. Lenient on purpose (some files report no duration or
     * no has-audio flag): a file is only rejected here when it reports neither;
     * [decodes] is the real test. A null duration means "playable, don't split".
     */
    private fun probe(file: File): Probe? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (!hasAudio && duration == null) return null
            Probe(duration)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Can the mixer decode [file]? It plays imports through the platform's own
     * decoders (MIXER_V2_PLAN.md), so a format the phone lacks is turned away
     * here rather than showing a DECODE ERR card on first play. Decodes the
     * first block only.
     */
    private fun decodes(file: File): Boolean =
        runCatching {
            PcmStreamDecoder.open(appContext, Uri.fromFile(file).toString()).use { it.read() != null }
        }.onFailure { Log.w("Drift", "Import decode check failed: ${file.name}", it) }
            .getOrDefault(false)

    /** ".ogg" etc. from the picked file's name (the decoder sniffs the content anyway). */
    private fun extensionOf(uri: Uri): String {
        val ext = displayNameOf(uri)?.substringAfterLast('.', "").orEmpty()
        return if (ext.isBlank() || ext.length > 5 || !ext.all(Char::isLetterOrDigit)) "" else ".${ext.lowercase()}"
    }

    // ── Persistence ─────────────────────────────────────────────────────────

    /** Drops entries whose files are gone (e.g. metadata restored from a backup
     *  that excluded the audio itself) rather than offering dead cards. */
    private fun load(): List<CustomSound> {
        if (!indexFile.exists()) return emptyList()
        val all = runCatching {
            PresetStore.DriftJson.decodeFromString<List<CustomSound>>(indexFile.readText())
        }.getOrDefault(emptyList())
        val alive = all.filter { s -> s.segments.isNotEmpty() && s.segments.all { fileFor(s, it.file).exists() } }
        if (alive.size != all.size) {
            runCatching { indexFile.writeText(PresetStore.DriftJson.encodeToString(alive)) }
        }
        return alive
    }

    private fun loadTrims(): Map<String, Float> {
        val stored = if (trimsFile.exists()) {
            runCatching { PresetStore.DriftJson.decodeFromString<Map<String, Float>>(trimsFile.readText()) }
                .getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        val prefs = appContext.getSharedPreferences(LIBRARY_PREFS, Context.MODE_PRIVATE)
        val from = prefs.getInt(KEY_TRIMS_VERSION, 0)
        if (from >= TRIMS_VERSION) return stored
        val migrated = migrateTrims(stored, from)
        if (migrated != stored) {
            runCatching { trimsFile.writeText(PresetStore.DriftJson.encodeToString(migrated)) }
        }
        prefs.edit { putInt(KEY_TRIMS_VERSION, TRIMS_VERSION) }
        return migrated
    }

    private fun save() {
        val snapshot = _custom.value
        runCatching { indexFile.writeText(PresetStore.DriftJson.encodeToString(snapshot)) }
    }

    private const val MAX_FILE_BYTES = 200L * 1024 * 1024
    private const val LIBRARY_PREFS = "drift_library"
    private const val KEY_TRIMS_VERSION = "trims_version"
}

/**
 * Copies [input] to [output] and returns the byte count, or null as soon as it
 * passes [limit] — so an oversized pick is abandoned early instead of being
 * copied in full first and only then rejected.
 */
internal fun copyCapped(input: InputStream, output: OutputStream, limit: Long): Long? {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) return total
        total += read
        if (total > limit) return null
        output.write(buffer, 0, read)
    }
}
