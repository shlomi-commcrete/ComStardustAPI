package com.commcrete.stardust.room.new_db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.commcrete.stardust.room.new_db.message.MessageChangeEvent
import com.commcrete.stardust.room.new_db.message.MessageEntity
import com.commcrete.stardust.room.new_db.message.MessageExtraData
import com.commcrete.stardust.room.new_db.message.MessageState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A chat hears about its own messages and nothing else, by id, with a seen mark kept apart from
 * a real change — the contract the open chat's live list is built on.
 */
@RunWith(AndroidJUnit4::class)
class MessageChangeFeedTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: AppRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).addCallback(AppDatabase.CREATE_CALLBACK).build()
        repo = AppRepository(
            db.appChatsDao(),
            db.appContactsDao(),
            db.appMessagesDao(),
            db.appContactIdentityLogDao(),
            database = db,
        )
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO chats (id, name, type) VALUES ('a', 'A', 'PRIVATE'), ('b', 'B', 'PRIVATE')"
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun received(chatId: String): Int =
        db.appMessagesDao().addMessage(
            MessageEntity(chatId = chatId, senderID = "s", receiverID = "r", extraData = MessageExtraData.Text("in"), state = MessageState.RECEIVED)
        ).toInt()

    @Test
    fun aChatHearsOnlyItsOwnChangesWithSeenApart() = runBlocking {
        val events = Channel<MessageChangeEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) {
            repo.observeMessageChanges("a").collect { events.send(it) }
        }
        // Every subscription opens with Reload, once live: the moment to read the state.
        assertEquals(MessageChangeEvent.Reload, next(events))
        // The reader starts with the repository and must have read its starting point.
        delay(START_MS)

        received("b")
        assertNull("another chat's message woke this one", withTimeoutOrNull(QUIET_MS) { events.receive() })

        val id = received("a")
        assertEquals(MessageChangeEvent.Changes(changed = setOf(id), seen = emptySet()), next(events))

        db.appMessagesDao().updateMessageState(id.toLong(), MessageState.SEEN)
        assertEquals(MessageChangeEvent.Changes(changed = emptySet(), seen = setOf(id)), next(events))

        collector.cancel()
    }

    private suspend fun next(events: Channel<MessageChangeEvent>): MessageChangeEvent =
        withTimeout(WAIT_MS) { events.receive() }

    private companion object {
        const val START_MS = 500L
        const val QUIET_MS = 1_000L
        const val WAIT_MS = 5_000L
    }
}
