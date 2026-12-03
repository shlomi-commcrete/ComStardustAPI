package com.commcrete.stardust.room.new_db.message

import androidx.sqlite.db.SupportSQLiteDatabase
import com.commcrete.stardust.util.LogType
import com.commcrete.stardust.util.StardustLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn

/**
 * What changed in one chat's messages since the last event.
 *
 * Consumers re-read [Changes.changed] by id: an id that comes back is new or rewritten, one that
 * does not was deleted, archived or moved away. Re-reading is idempotent, so an event that
 * repeats a change the consumer already loaded does no harm.
 */
sealed interface MessageChangeEvent {

    /**
     * [changed]: inserted, rewritten, deleted or moved — re-read them.
     * [seen]: only marked read (incoming RECEIVED → SEEN, nothing else changed). Nothing a
     * bubble draws, so a message list can skip it; unread counts cannot.
     * An id in both is reported in [changed] only.
     */
    data class Changes(val changed: Set<Int>, val seen: Set<Int>) : MessageChangeEvent

    /**
     * Read the state afresh: sent first on every subscription, and again when changes were missed
     * (the log was pruned past the reader, or reading failed).
     */
    object Reload : MessageChangeEvent
}

/**
 * The `message_changes` log: the triggers that fill it, and the one reader that hands it out.
 *
 * Triggers, not an event emitted from Kotlin: about 27 DAO statements write `messages`, and the
 * foreign-key cascades from `chats` (delete, id change) write it with no Kotlin involved. A
 * trigger sees every one of them; a hand-written emit goes stale the first time a write forgets
 * it, and the chat that misses it silently stops updating.
 */
object MessageChangeLog {

    private const val TAG = "MessageChangeLog"

    /**
     * Log rows kept. A reader more than this far behind has lost changes and reloads (see
     * [MessageChangeFeed]); the reader drains the log after every write, so in practice it is
     * never more than one write transaction behind. A seen-range write over a whole chat is the
     * largest single transaction, and stays far below this.
     */
    const val RETAINED_CHANGES = 5000L

    /** Pruning runs on every [PRUNE_EVERY]th row, not on every row. */
    private const val PRUNE_EVERY = 500L

    /**
     * Every `messages` column except `id` and `state`, as `OLD.c IS NEW.c AND …`: an update that
     * changes none of them and moves state 2 → 1 is a seen mark only. A column added to
     * `messages` must be added here, or an update to it alone would be logged SEEN and a list
     * would skip it.
     */
    private const val ONLY_STATE_CHANGED =
        "OLD.chat_id IS NEW.chat_id AND OLD.sender_id IS NEW.sender_id " +
            "AND OLD.receiver_id IS NEW.receiver_id AND OLD.extra_data IS NEW.extra_data " +
            "AND OLD.type IS NEW.type AND OLD.epoch_time_ms IS NEW.epoch_time_ms"

    /** RECEIVED(2) → SEEN(1) with nothing else changed. MessageState ids; see [MessageChangeKind]. */
    private const val IS_SEEN_MARK = "OLD.state = 2 AND NEW.state = 1 AND $ONLY_STATE_CHANGED"

    /**
     * Run by `MIGRATION_2_3` and by the database's `onCreate` callback — Room creates tables from
     * entities but never triggers, so both paths need these, and both use this one list.
     * `IF NOT EXISTS` so running it twice is harmless. Kind literals are [MessageChangeKind] ids.
     */
    val CREATE_TRIGGERS: List<String> = listOf(
        """CREATE TRIGGER IF NOT EXISTS `message_changes_on_insert` AFTER INSERT ON `messages`
           BEGIN INSERT INTO `message_changes` (`message_id`, `chat_id`, `kind`)
                 VALUES (NEW.id, NEW.chat_id, 0); END""",
        """CREATE TRIGGER IF NOT EXISTS `message_changes_on_seen` AFTER UPDATE ON `messages`
           WHEN $IS_SEEN_MARK
           BEGIN INSERT INTO `message_changes` (`message_id`, `chat_id`, `kind`)
                 VALUES (NEW.id, NEW.chat_id, 3); END""",
        """CREATE TRIGGER IF NOT EXISTS `message_changes_on_update` AFTER UPDATE ON `messages`
           WHEN NOT ($IS_SEEN_MARK)
           BEGIN INSERT INTO `message_changes` (`message_id`, `chat_id`, `kind`)
                 VALUES (NEW.id, NEW.chat_id, 1); END""",
        // The chat a moved row left must see it go; the update trigger above logs the arrival.
        """CREATE TRIGGER IF NOT EXISTS `message_changes_on_move` AFTER UPDATE OF `chat_id` ON `messages`
           WHEN OLD.chat_id IS NOT NEW.chat_id
           BEGIN INSERT INTO `message_changes` (`message_id`, `chat_id`, `kind`)
                 VALUES (OLD.id, OLD.chat_id, 2); END""",
        """CREATE TRIGGER IF NOT EXISTS `message_changes_on_delete` AFTER DELETE ON `messages`
           BEGIN INSERT INTO `message_changes` (`message_id`, `chat_id`, `kind`)
                 VALUES (OLD.id, OLD.chat_id, 2); END""",
        """CREATE TRIGGER IF NOT EXISTS `message_changes_prune` AFTER INSERT ON `message_changes`
           WHEN NEW.seq % $PRUNE_EVERY = 0
           BEGIN DELETE FROM `message_changes` WHERE `seq` <= NEW.seq - $RETAINED_CHANGES; END""",
    )

    fun createTriggers(db: SupportSQLiteDatabase) {
        CREATE_TRIGGERS.forEach(db::execSQL)
    }

    internal fun logReaderFailure(error: Throwable) {
        // Cause only: a database error message can quote the row it failed on.
        StardustLog.w(LogType.STORAGE, TAG, "Change reader failed, consumers reload: ${error.javaClass.simpleName}")
    }
}

/**
 * The one reader of `message_changes` for the process. It wakes on every write (Room invalidates
 * per table), reads only the rows added since its last pass, and hands them out per chat —
 * so a screen wakes only for its own chat, however many screens observe.
 *
 * Runs from construction, not from the first subscriber: started on demand, its starting point
 * would be read after the subscriber's own first read, and a write landing between the two would
 * be in neither. One indexed MAX per write while nobody listens is the price.
 */
internal class MessageChangeFeed(
    private val dao: MessageChangeDao,
    scope: CoroutineScope,
    /** False once the database is closed: the reader stops instead of retrying forever. */
    private val isOpen: () -> Boolean,
) {
    private class Batch(val rows: List<MessageChangeEntity>?)   // null rows = reload

    private val batches: SharedFlow<Batch> = flow {
        // Starts at the present: a consumer loads its own window and needs only what follows.
        var last = dao.maxSeq() ?: 0L
        dao.observeMaxSeq().collect { max ->
            if (max == null || max <= last) return@collect
            val oldestKept = dao.minSeq() ?: return@collect
            if (oldestKept > last + 1) {
                last = max
                emit(Batch(null))
                return@collect
            }
            while (true) {
                val page = dao.changesAfter(last, PAGE)
                if (page.isEmpty()) break
                last = page.last().seq
                emit(Batch(page))
                if (page.size < PAGE) break
            }
        }
    }
        .retryWhen { cause, _ ->
            MessageChangeLog.logReaderFailure(cause)
            emit(Batch(null))
            if (!isOpen()) return@retryWhen false
            delay(RETRY_DELAY_MS)
            true
        }
        .shareIn(scope, SharingStarted.Eagerly)

    /**
     * Changes to [chatId]'s messages. Hot, nothing replayed — so the first event is always
     * [MessageChangeEvent.Reload], sent once the subscription is live: a read made on it misses
     * nothing, since every later write arrives as an event.
     */
    fun observe(chatId: String): Flow<MessageChangeEvent> = batches.onSubscription { emit(Batch(null)) }.mapNotNull { batch ->
        val rows = batch.rows ?: return@mapNotNull MessageChangeEvent.Reload
        val changed = HashSet<Int>()
        val seen = HashSet<Int>()
        for (row in rows) {
            if (row.chatId != chatId) continue
            if (row.kind == MessageChangeKind.SEEN.id) seen += row.messageId else changed += row.messageId
        }
        seen -= changed
        if (changed.isEmpty() && seen.isEmpty()) null
        else MessageChangeEvent.Changes(changed, seen)
    }

    private companion object {
        const val PAGE = 500
        const val RETRY_DELAY_MS = 1_000L
    }
}
