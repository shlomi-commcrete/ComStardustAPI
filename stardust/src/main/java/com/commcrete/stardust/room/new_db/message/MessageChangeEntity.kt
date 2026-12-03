package com.commcrete.stardust.room.new_db.message

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One write to a `messages` row, appended by the triggers in [MessageChangeLog] — never by
 * Kotlin. Room tells an observer only that a table changed; this row says which message, in
 * which chat, and how, so a screen can wake for its own chat and re-read only those rows.
 *
 * No foreign key: the row must outlive the message it describes (a delete is a change too).
 */
@Entity(tableName = "message_changes")
data class MessageChangeEntity(
    @PrimaryKey(autoGenerate = true)
    val seq: Long = 0,

    @ColumnInfo(name = "message_id")
    val messageId: Int,

    /** Null when the message had none — `messages.chat_id` is nullable. */
    @ColumnInfo(name = "chat_id")
    val chatId: String?,

    /** A [MessageChangeKind.id]. */
    @ColumnInfo(name = "kind")
    val kind: Int,
)

/**
 * Persisted by id, written by trigger SQL: ids must match the literals in [MessageChangeLog]
 * and are never renumbered.
 */
enum class MessageChangeKind(val id: Int) {
    INSERT(0),
    UPDATE(1),

    /** Deleted, or moved to another chat — logged against the chat it left. */
    DELETE(2),

    /** An incoming message read and nothing else about it changed: RECEIVED(2) → SEEN(1). */
    SEEN(3);

    companion object {
        fun fromId(id: Int): MessageChangeKind? = values().firstOrNull { it.id == id }
    }
}
