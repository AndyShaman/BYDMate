package com.bydmate.app.data.local.database

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.di.AppModule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration27to28Test {

    private val dbName = "migration-test-27-28.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun `schema version is at least 28`() {
        assertTrue(AppDatabase.SCHEMA_VERSION >= 28)
    }

    @Test
    fun `RuleEntity defaults constraintLogic to AND and constraints to empty array`() {
        val rule = RuleEntity(name = "r", triggers = "[]", actions = "[]")
        assertEquals("AND", rule.constraintLogic)
        assertEquals("[]", rule.constraints)
    }

    @Test
    fun `27 to 28 preserves existing automation_rules rows with default constraint columns`() {
        helper.createDatabase(dbName, 27).use { old ->
            old.execSQL(
                "INSERT INTO automation_rules " +
                    "(id, name, enabled, trigger_logic, triggers, actions, cooldown_seconds, " +
                    "require_park, confirm_before_execute, fire_once_per_trip, play_sound, " +
                    "last_triggered_at, trigger_count, created_at) " +
                    "VALUES (1, 'Morning heat', 1, 'AND', '[]', '[]', 60, 0, 0, 1, 0, 12345, 3, 9999)",
            )
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 28, true, AppModule.MIGRATION_27_28)

        migrated.query(
            "SELECT id, name, enabled, trigger_logic, triggers, actions, cooldown_seconds, " +
                "require_park, confirm_before_execute, fire_once_per_trip, play_sound, " +
                "last_triggered_at, trigger_count, created_at, constraint_logic, constraints " +
                "FROM automation_rules WHERE id = 1",
        ).use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(1L, c.getLong(0))
            assertEquals("Morning heat", c.getString(1))
            assertEquals(1, c.getInt(2))
            assertEquals("AND", c.getString(3))
            assertEquals("[]", c.getString(4))
            assertEquals("[]", c.getString(5))
            assertEquals(60, c.getInt(6))
            assertEquals(0, c.getInt(7))
            assertEquals(0, c.getInt(8))
            assertEquals(1, c.getInt(9))
            assertEquals(0, c.getInt(10))
            assertEquals(12345L, c.getLong(11))
            assertEquals(3, c.getInt(12))
            assertEquals(9999L, c.getLong(13))
            assertEquals("AND", c.getString(14))
            assertEquals("[]", c.getString(15))
        }

        migrated.execSQL(
            "INSERT INTO automation_rules " +
                "(name, enabled, trigger_logic, triggers, actions, cooldown_seconds, " +
                "require_park, confirm_before_execute, fire_once_per_trip, play_sound, " +
                "trigger_count, created_at, constraint_logic, constraints) " +
                "VALUES ('Winter', 1, 'AND', '[]', '[]', 30, 0, 0, 0, 0, 0, 20000, 'OR', '[{\"kind\":\"internet_connected\"}]')",
        )
        migrated.query(
            "SELECT constraint_logic, constraints FROM automation_rules WHERE name = 'Winter'",
        ).use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals("OR", c.getString(0))
            assertEquals("[{\"kind\":\"internet_connected\"}]", c.getString(1))
        }
        migrated.close()
    }

    @Test
    fun `withMigrations upgrades v27 database to v28 through Room DAO`() = runBlocking {
        helper.createDatabase(dbName, 27).use { old ->
            old.execSQL(
                "INSERT INTO automation_rules " +
                    "(id, name, enabled, trigger_logic, triggers, actions, cooldown_seconds, " +
                    "require_park, confirm_before_execute, fire_once_per_trip, play_sound, " +
                    "last_triggered_at, trigger_count, created_at) " +
                    "VALUES (7, 'Legacy', 1, 'OR', '[]', '[]', 45, 1, 0, 0, 1, NULL, 0, 5000)",
            )
        }

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = AppModule.withMigrations(
            Room.databaseBuilder(ctx, AppDatabase::class.java, dbName).allowMainThreadQueries(),
        ).build()
        try {
            val loaded = db.ruleDao().getById(7L)!!
            assertEquals("Legacy", loaded.name)
            assertEquals("OR", loaded.triggerLogic)
            assertEquals("AND", loaded.constraintLogic)
            assertEquals("[]", loaded.constraints)
        } finally {
            db.close()
        }
    }
}
