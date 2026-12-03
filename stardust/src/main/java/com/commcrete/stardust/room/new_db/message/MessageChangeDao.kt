package com.commcrete.stardust.room.new_db.message

import androidx.room.Dao
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Reads of `message_changes`. Rows are written only by the triggers in [MessageChangeLog]. */
@Dao
interface MessageChangeDao {

    /** Re-runs on every write to `message_changes`, i.e. on every write to `messages`. */
    @Query("SELECT MAX(seq) FROM message_changes")
    fun observeMaxSeq(): Flow<Long?>

    @Query("SELECT MAX(seq) FROM message_changes")
    suspend fun maxSeq(): Long?

    /** Oldest row the pruning trigger has kept; a reader behind it has missed changes. */
    @Query("SELECT MIN(seq) FROM message_changes")
    suspend fun minSeq(): Long?

    @Query("SELECT * FROM message_changes WHERE seq > :afterSeq ORDER BY seq ASC LIMIT :limit")
    suspend fun changesAfter(afterSeq: Long, limit: Int): List<MessageChangeEntity>
}
