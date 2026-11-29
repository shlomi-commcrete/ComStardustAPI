package com.commcrete.stardust.util

import com.commcrete.stardust.StardustAPIPackage
import com.commcrete.stardust.util.FileSender.OnFileStatusChange
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class FileSendForwarderTest {

    private val send = FileUtils.FileTransferData.Send(
        id = "S1",
        chatId = "chat",
        stardustAPIPackage = StardustAPIPackage(senderId = "A", receiverId = "B"),
        file = File("x.bin"),
        fileType = FileUtils.FileType.File,
        numOfPackages = 3,
    )

    private class Recorder(private val who: String, private val calls: MutableList<String>) : OnFileStatusChange {
        override fun startSending(data: FileUtils.FileTransferData.Send) { calls += "$who start" }
        override fun messageSaved(data: FileUtils.FileTransferData.Send) { calls += "$who saved" }
        override fun updateStep(data: FileUtils.FileTransferData.Send, percentage: Int) { calls += "$who step $percentage" }
        override fun finishSending(data: FileUtils.FileTransferData.Send) { calls += "$who finish" }
    }

    @Test
    fun `each event reaches the caller, then the observer, and the end settles the send once`() {
        val calls = mutableListOf<String>()
        val forwarder = FileSendForwarder(Recorder("caller", calls), { Recorder("observer", calls) }, { calls += "settled $it" })
        forwarder.startSending(send)
        forwarder.updateStep(send, 40)
        forwarder.finishSending(send)
        assertEquals(
            listOf("caller start", "observer start", "caller step 40", "observer step 40", "caller finish", "observer finish", "settled S1"),
            calls,
        )
    }

    @Test
    fun `no observer is fine`() {
        val calls = mutableListOf<String>()
        FileSendForwarder(Recorder("caller", calls), { null }, {}).startSending(send)
        assertEquals(listOf("caller start"), calls)
    }

    /** It was dropped here, so the caller never learned the send's messageId before the first step. */
    @Test
    fun `the saved message reaches the caller and the observer`() {
        val calls = mutableListOf<String>()
        FileSendForwarder(Recorder("caller", calls), { Recorder("observer", calls) }, { calls += "settled" }).messageSaved(send)
        assertEquals(listOf("caller saved", "observer saved"), calls)
    }
}
