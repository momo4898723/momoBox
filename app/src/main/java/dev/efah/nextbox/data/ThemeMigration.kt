package dev.efah.nextbox.data

/**
 * One-time momoBox theme migration (1.0.1).
 *
 * The prebuilt core shipped with auto + pink (#F472B6) defaults. A fresh
 * install, or a 1.0.0 install still on that default, is moved once to
 * forced dark + warm gold / silver-white duo. A user-picked non-pink
 * accent is left alone.
 *
 * The migration is only marked done after the settings save succeeds
 * (or when there is nothing to save). If saving fails, the marker is
 * NOT written, so the next start retries.
 */
object ThemeMigration {
    const val MARKER = "momobox_theme_v1"
    const val LEGACY_PINK = "#F472B6"
    const val GOLD = "#D4A24E"
    const val SILVER = "#C0C8D4"

    enum class Outcome { MIGRATED, ALREADY_CUSTOM, SAVE_FAILED, ALREADY_DONE }

    /**
     * @param alreadyDone whether the marker was already written
     * @param accentColor current accent colour from settings
     * @param save persists the new theme; must throw on failure
     * @param markDone writes the migration marker
     * @param refresh reloads state after a successful save
     */
    fun run(
        alreadyDone: Boolean,
        accentColor: String,
        save: () -> Unit,
        markDone: () -> Unit,
        refresh: () -> Unit = {},
    ): Outcome {
        if (alreadyDone) return Outcome.ALREADY_DONE
        if (!accentColor.equals(LEGACY_PINK, ignoreCase = true)) {
            // User already picked their own colour: nothing to migrate.
            markDone()
            return Outcome.ALREADY_CUSTOM
        }
        return try {
            save()
            refresh()
            markDone()
            Outcome.MIGRATED
        } catch (e: Exception) {
            // Do not mark done: retry on next start.
            Outcome.SAVE_FAILED
        }
    }
}
