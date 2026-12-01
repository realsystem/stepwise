package app.stepwise.data

import app.stepwise.data.db.StepwiseDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the "no destructive migrations" rule: every schema version needs an exported schema file and a migration
 * from the previous version. Adding an entity without bumping VERSION and adding a Migration fails here.
 */
class MigrationPolicyTest {
    @Test
    fun everyVersionHasAMigrationFromThePreviousOne() {
        assertEquals(StepwiseDatabase.VERSION - 1, StepwiseDatabase.MIGRATIONS.size)
        val versions = StepwiseDatabase.MIGRATIONS.map { it.startVersion to it.endVersion }
        versions.forEachIndexed { i, (start, end) ->
            assertEquals(i + 1, start)
            assertEquals(i + 2, end)
        }
    }

    @Test
    fun schemaFileExistsForTheCurrentVersion() {
        val file = File("schemas/${StepwiseDatabase::class.java.name}/${StepwiseDatabase.VERSION}.json")
        assertTrue("missing ${file.absolutePath}", file.exists())
    }

    @Test
    fun databaseNeverFallsBackToDestructiveMigration() {
        val src = File("src/main/java/app/stepwise/data/db/StepwiseDatabase.kt").readText()
        assertTrue(!src.contains("fallbackToDestructiveMigration("))
    }
}
