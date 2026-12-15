package com.commcrete.stardust.util

import com.commcrete.stardust.stardust.StardustPackageUtils
import com.commcrete.stardust.stardust.model.StardustControlByte
import com.commcrete.stardust.stardust.model.StardustPackage
import com.commcrete.stardust.stardust.model.V2DataPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [FileReceiverV2.settleOnReplace]: a transfer replaced by the same sender's next one is settled
 * from what arrived before [FileReceiverV2.dispose] drops it. Dropped unsettled, the host never
 * heard of it again and its progress bar stayed in flight.
 *
 * Driven header-less on purpose: with no header there is no row and no host snapshot, so the
 * settle reaches its outcome — the completion callback — without the database or the host.
 */
class FileReceiverV2SettleOnReplaceTest {

    private val completions = AtomicInteger()
    private val completed = CountDownLatch(1)

    private val receiver = FileReceiverV2(
        stardustPackage = StardustPackage(
            syncBytes = arrayOf(),
            destinationBytes = arrayOf(),
            sourceBytes = arrayOf(),
            stardustControlByte = StardustControlByte(),
            stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
            length = 0,
            data = arrayOf(),
        ),
        transferKey = "t",
        startedAtMs = 0L,
        onComplete = {
            completions.incrementAndGet()
            completed.countDown()
        },
    )

    // Far too few to rebuild anything: the settle can only fail.
    private fun holdOnePacket() =
        receiver.addDataPacket(V2DataPacket(rsIndex = 1, meta = 10, payload = ByteArray(58)))

    @Test
    fun `replaced unsettled transfer is settled before it is dropped`() {
        holdOnePacket()
        receiver.settleOnReplace()
        receiver.dispose()

        assertTrue("settled well before the 30 s gap timer", completed.await(5, TimeUnit.SECONDS))
        assertEquals(1, completions.get())
    }

    @Test
    fun `dispose alone reports nothing - why the replace path settles first`() {
        holdOnePacket()
        receiver.dispose()

        assertFalse(completed.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun `settling a replaced transfer twice reports it once`() {
        holdOnePacket()
        receiver.settleOnReplace()
        receiver.settleOnReplace()
        receiver.dispose()

        assertTrue(completed.await(5, TimeUnit.SECONDS))
        // Anything still queued on the lane would have run by now.
        Thread.sleep(200)
        assertEquals(1, completions.get())
    }
}
