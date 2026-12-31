package dev.efah.nextbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeMigrationTest {
    @Test
    fun saveSuccess_marksDoneAfterRefresh() {
        val order = mutableListOf<String>()
        val outcome = ThemeMigration.run(
            alreadyDone = false,
            accentColor = "#F472B6",
            save = { order += "save" },
            markDone = { order += "mark" },
            refresh = { order += "refresh" },
        )
        assertEquals(ThemeMigration.Outcome.MIGRATED, outcome)
        assertEquals(listOf("save", "refresh", "mark"), order)
    }

    @Test
    fun saveFailure_doesNotMarkDone_soNextStartRetries() {
        var marked = false
        val outcome = ThemeMigration.run(
            alreadyDone = false,
            accentColor = "#f472b6",
            save = { throw RuntimeException("disk full") },
            markDone = { marked = true },
        )
        assertEquals(ThemeMigration.Outcome.SAVE_FAILED, outcome)
        assertFalse("marker must not be written on save failure", marked)
    }

    @Test
    fun customColour_isLeftAlone_andMarkedDone() {
        var saved = false
        var marked = false
        val outcome = ThemeMigration.run(
            alreadyDone = false,
            accentColor = "#1370F3",
            save = { saved = true },
            markDone = { marked = true },
        )
        assertEquals(ThemeMigration.Outcome.ALREADY_CUSTOM, outcome)
        assertFalse(saved)
        assertTrue(marked)
    }

    @Test
    fun pinkFamily_migrates_goldDoesNot() {
        assertTrue(ThemeMigration.isPinkFamily("#F472B6"))
        assertTrue(ThemeMigration.isPinkFamily("#EC4899"))
        assertFalse(ThemeMigration.isPinkFamily("#D4A24E"))
        assertFalse(ThemeMigration.isPinkFamily("#1370F3"))
    }

    @Test
    fun alreadyDone_isNoOp() {
        var touched = false
        val outcome = ThemeMigration.run(
            alreadyDone = true,
            accentColor = "#F472B6",
            save = { touched = true },
            markDone = { touched = true },
        )
        assertEquals(ThemeMigration.Outcome.ALREADY_DONE, outcome)
        assertFalse(touched)
    }
}
