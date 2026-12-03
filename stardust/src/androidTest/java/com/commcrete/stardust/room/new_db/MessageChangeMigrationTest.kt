package com.commcrete.stardust.room.new_db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 2 → 3 adds the message change log. The history must come through untouched, the
 * log must start empty, and every kind of write — including the foreign-key cascades from
 * `chats`, which no Kotlin code sees — must be logged by the triggers the migration creates.
 *
 * Also checked by hand on a copy of a real v2 database pulled from the XCover (1098 messages,
 * 41 chats; 2026-12-03); that file holds operational data and is not committed.
 */
@RunWith(AndroidJUnit4::class)
class MessageChangeMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    private val name = "message-change-migration-test"

    @Test
    fun historyKeptLogEmptyAndEveryWriteLogged() {
        helper.createDatabase(name, 2).use { v2 ->
            v2.execSQL("INSERT INTO chats (id, name, type) VALUES ('a', 'A', 'PRIVATE'), ('b', 'B', 'GROUP')")
            v2.execSQL(message(1, "a", state = 2))
            v2.execSQL(message(2, "a", state = 2))
            v2.execSQL(message(3, "b", state = 0))
        }

        val db = helper.runMigrationsAndValidate(name, 3, true, AppDatabase.MIGRATION_2_3)
        db.execSQL("PRAGMA foreign_keys = ON")

        assertEquals(3, count(db, "SELECT COUNT(*) FROM messages"))
        assertEquals(0, count(db, "SELECT COUNT(*) FROM message_changes"))

        db.execSQL(message(4, "a", state = 2))
        assertLogged(db, listOf(Triple(4, "a", INSERT)))

        // Read: RECEIVED → SEEN and nothing else.
        db.execSQL("UPDATE messages SET state = 1 WHERE id = 1")
        assertLogged(db, listOf(Triple(1, "a", SEEN)))

        // Read and rewritten in one statement: not a seen mark, the content changed.
        db.execSQL("UPDATE messages SET state = 1, extra_data = 'x' WHERE id = 2")
        assertLogged(db, listOf(Triple(2, "a", UPDATE)))

        // Outgoing SENT → SEEN (the peer's ack shows a tick): an update, not a seen mark.
        db.execSQL("UPDATE messages SET state = 1 WHERE id = 3")
        assertLogged(db, listOf(Triple(3, "b", UPDATE)))

        // The chat's id changes; ON UPDATE CASCADE moves its messages.
        db.execSQL("UPDATE chats SET id = 'b2' WHERE id = 'b'")
        assertLogged(db, listOf(Triple(3, "b2", UPDATE), Triple(3, "b", DELETE)))

        // The chat is deleted; ON DELETE CASCADE removes its messages.
        db.execSQL("DELETE FROM chats WHERE id = 'a'")
        assertLogged(db, listOf(Triple(1, "a", DELETE), Triple(2, "a", DELETE), Triple(4, "a", DELETE)))

        db.close()
    }

    private fun message(id: Int, chatId: String, state: Int) =
        "INSERT INTO messages (id, chat_id, sender_id, receiver_id, extra_data, state, type, epoch_time_ms) " +
            "VALUES ($id, '$chatId', 's', 'r', NULL, $state, 'TEXT', $id)"

    private fun count(db: SupportSQLiteDatabase, sql: String): Int =
        db.query(sql).use { it.moveToFirst(); it.getInt(0) }

    /** The log rows since the last call, in any order, then clears the log. */
    private fun assertLogged(db: SupportSQLiteDatabase, expected: List<Triple<Int, String, Int>>) {
        val rows = mutableListOf<Triple<Int, String, Int>>()
        db.query("SELECT message_id, chat_id, kind FROM message_changes ORDER BY seq").use { c ->
            while (c.moveToNext()) rows += Triple(c.getInt(0), c.getString(1), c.getInt(2))
        }
        assertEquals(expected.toSet(), rows.toSet())
        assertEquals(expected.size, rows.size)
        db.execSQL("DELETE FROM message_changes")
    }

    private companion object {
        // MessageChangeKind ids, spelled out: the trigger SQL writes these literals.
        const val INSERT = 0
        const val UPDATE = 1
        const val DELETE = 2
        const val SEEN = 3
    }
}
