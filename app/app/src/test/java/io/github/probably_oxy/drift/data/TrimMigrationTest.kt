package io.github.probably_oxy.drift.data

import org.junit.Assert.assertEquals
import org.junit.Test

class TrimMigrationTest {

    private val saved = mapOf("marswind" to 6f, "lifesupport" to 4.5f, "rain" to -3f)

    @Test
    fun `first run drops trims for re-levelled sounds only`() {
        assertEquals(mapOf("rain" to -3f), SoundLibrary.migrateTrims(saved, fromVersion = 0))
    }

    @Test
    fun `already migrated leaves trims alone`() {
        assertEquals(saved, SoundLibrary.migrateTrims(saved, fromVersion = 1))
    }

    @Test
    fun `no saved trims stays empty`() {
        assertEquals(emptyMap<String, Float>(), SoundLibrary.migrateTrims(emptyMap(), fromVersion = 0))
    }

    @Test
    fun `reset ids are all built-in sounds`() {
        SoundLibrary.RESET_TRIMS.values.flatten().forEach { id ->
            assert(Catalogue.byId(id) != null) { "$id is not in the catalogue" }
        }
    }
}
