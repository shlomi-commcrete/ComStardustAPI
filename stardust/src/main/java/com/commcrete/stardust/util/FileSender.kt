package com.commcrete.stardust.util


import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.commcrete.bittell.util.bittel_package.model.StardustFilePackage
import com.commcrete.stardust.stardust.model.StardustFileStartPackage
import com.commcrete.stardust.enums.FunctionalityType
import com.commcrete.stardust.room.new_db.message.FileTransferCancellation
import com.commcrete.stardust.room.new_db.message.MessageEntity
import com.commcrete.stardust.room.new_db.message.MessageExtraData
import com.commcrete.stardust.room.new_db.message.MessageState
import com.commcrete.stardust.room.new_db.message.SendProgress
import com.commcrete.stardust.room.new_db.message.toDeliveryRd
import com.commcrete.stardust.stardust.StardustInitConnectionHandler.requireLocalSrcDst
import com.commcrete.stardust.stardust.StardustPackageUtils
import com.commcrete.stardust.stardust.model.config.CarrierType
import com.commcrete.stardust.stardust.model.config.PacketAirtime
import com.commcrete.stardust.stardust.model.StardustControlByte
import com.commcrete.stardust.util.CarriersUtils.getRadioToSend
import com.commcrete.stardust.util.FileUtils.FileType
import com.commcrete.stardust.util.FileUtils.decompressTextFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.commcrete.stardust.room.StardustStorage
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import com.commcrete.pign.PigN
import com.commcrete.stardust.util.FileUtils.FileTransferVersion
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

class FileSender(data: FileUtils.FileTransferData.Send) {

    /**
     * The transfer as every callback reports it. Replaced once, by a copy carrying
     * [FileUtils.FileTransferData.Send.originalSize], as soon as that is known — so
     * `startSending` carries 0 (unknown) and every callback after it the real figure.
     * The id never changes, so a host keying transfers by it sees one transfer.
     */
    @Volatile var data: FileUtils.FileTransferData.Send = data
        private set

    /** StardustLog, not Timber: the host app plants no Timber tree, so Timber output is lost. */
    private val LOG_TAG = "FileSender"


    // Simple vars suffice — these are private and never observed externally
    private var sendingPercentage = 0
    private var isComplete = false
    private val mutablePackagesMap: MutableMap<Float, StardustFilePackage> = mutableMapOf()
    private var current = 0f
    private var sendInterval: Long = DEFAULT_SEND_INTERVAL_MS
    private var packagesSent = 0
    private var onFileStatusChange: OnFileStatusChange? = null
    private val handler: Handler = Handler(Looper.getMainLooper())
    var randomMisses: MutableSet<Int> = mutableSetOf()

    /**
     * Row id of the local copy of this message, persisted by [saveLocalMessages] before
     * the first package goes out so that any later failure has a row to land on. Null
     * only if that write itself failed.
     */
    @Volatile private var messageId: Long? = null

    /**
     * Per-package lines (a dropped package, a failed progress write) log once per transfer.
     * Reset when [sendFile] starts; its repeats are summarised when the send settles.
     */
    private val logOnce = LogOnce()

    /** Packages that had no radio to go out on. Logged at [finishSending]; never confirmed. */
    private var packagesDropped = 0

    /**
     * The attachment as it was saved, kept so each progress write can re-send it with only its
     * [SendProgress] changed. Null until [saveLocalMessages] has written the row.
     */
    @Volatile private var savedAttachment: MessageExtraData.Attachment? = null

    /** Packages in the codeword, as announced in the start package. Set in [sendFile]. */
    private var totalPackages = 0

    /** The encoder, kept for its exact recoverability rule. Null when the send carries no parity. */
    @Volatile private var reedSolomon: ReedSolomon? = null

    /**
     * Which package the [pendingTicket] belongs to — [START_PACKAGE_INDEX] for the start package,
     * its codeword index otherwise — or null when there is no ticket (nothing sent for this step,
     * or the package was dropped). Read when the ticket is claimed, which is the moment the
     * package counts as sent: see [confirmPendingPackage].
     */
    @Volatile private var pendingPackageIndex: Int? = null

    /**
     * The file's size before gzip, for the row and the start package — see [computeOriginalSize].
     * Lazy so the gzip is read once, and only on the send's IO coroutine: the first read is in
     * [saveLocalMessages].
     */
    private val originalSize: Int by lazy { computeOriginalSize() }

    /** Whether the start package went out. Without it the receiver never learns of the transfer. */
    private val startConfirmed = AtomicBoolean(false)

    /** Codeword indices of the packages that went out — see [SendProgress] for what counts. */
    private val confirmedIndices: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Serializes the progress writes so a later count can never be overwritten by an earlier one. */
    private val progressWrites = Mutex()

    /** When [recordProgress] last wrote, on the elapsed-realtime clock. On [handler]'s thread. */
    @Volatile private var lastProgressWriteMs = 0L

    /**
     * Positions in [mutablePackagesMap] that carry Reed-Solomon parity rather than file
     * data, as reported by the encoder. Empty when the transfer carries no parity.
     *
     * Deliberately taken from the encoder instead of assumed to be the tail: a codeword
     * longer than 255 packages is split into blocks and each block's parity follows that
     * block's data, so the parity packages are interleaved.
     */
    private var parityIndices: Set<Int> = emptySet()

    // V2-only send state — unused for V1 (default values are benign)
    private var v2TotalSlots = 0        // N = K + P (all RS slots, header is slot 0)
    private var v2ParityCount = 0       // P
    private var v2PendingCopyLevel = 0  // copy level to inject before the next slot (0 = none)
    private var v2HeaderWirePacket: IntArray? = null  // 63-int header wire packet (copy=0)

    /** Data / parity packages actually queued to the radio so far. */
    private var dataPackagesSent = 0
    private var sparePackagesSent = 0

    /**
     * Claimed by whichever terminal outcome comes first, so a send is reported — and
     * written — as failed or finished exactly once. A disconnect arriving right after
     * the last package must not fail a transfer that completed.
     */
    private val terminalOutcomeClaimed = AtomicBoolean(false)

    /**
     * Raised by [stopSendingPackages] and never lowered — one [FileSender] serves one
     * send, so a cancelled sender stays cancelled.
     *
     * This is the send's actual stop signal, and it has to be, because most of a send
     * happens off the timer: [sendFile] hands back a progress ring immediately and then
     * does the preparation — saving the row, chunking the file, Reed-Solomon encoding
     * thousands of packages — on a detached coroutine, seconds of work during which
     * removing the timer stops nothing because no timer has been posted yet. Every step
     * that would otherwise carry on past a cancel checks this first.
     */
    private val cancelled = AtomicBoolean(false)

    /**
     * Claimed by whoever records the cancel, so the row is written and
     * [OnFileStatusChange.cancelledSending] raised exactly once. Both the canceller and
     * the send coroutine may reach it: the canceller cannot write a row that
     * [saveLocalMessages] has not created yet, so whichever of the two finds an id first
     * does the write.
     */
    private val cancelRecorded = AtomicBoolean(false)

    /**
     * Raised once [saveLocalMessages] has returned, whatever its outcome — so a null
     * [messageId] can be told apart: before this, the row is still coming and a cancel
     * has to wait for it; after, there will never be one and the cancel is reported as
     * it stands.
     */
    private val localRowSettled = AtomicBoolean(false)

    /**
     * A failure claimed while [saveLocalMessages] was still writing the row — a disconnect
     * landing in the preparation, typically. There was no row to fail yet, and the row that
     * was about to appear would otherwise sit at SENDING. Same handshake as a cancel: the
     * failer writes this and then reads [localRowSettled]; the send coroutine raises
     * [localRowSettled] and then reads this — so one of the two always records it, and
     * [failureRecorded] keeps it to one.
     */
    @Volatile private var failureWithoutRow: FileReceiver.FileFailure? = null

    /** Claimed by whichever of [failTransfer] and the send coroutine writes the failure. */
    private val failureRecorded = AtomicBoolean(false)

    /**
     * The [TxEndGate] ticket of the package last handed to the radio, or null when there is
     * none to wait on (nothing sent yet for this step, the package was dropped, or the send is
     * over). Whichever of its TxEnd and the interval timer claims it sends the next package.
     */
    @Volatile private var pendingTicket: TxEndGate.Ticket? = null

    /** The interval ran out. */
    private val runnable: Runnable = Runnable {
        // Cancelled between this runnable being posted and it running: send nothing and,
        // by not rescheduling, end the chain here.
        if (cancelled.get()) return@Runnable
        // TxEnd already claimed this step and has posted the next send itself.
        val ticket = pendingTicket
        if (ticket != null && !ticket.claimByTimeout()) return@Runnable
        // An interval only stands in for TxEnd while the link is up. Found down here without a
        // disconnect event having reached failOnDisconnect yet: settle the send the same way
        // now, rather than count the package and hand the next one to a dead link.
        if (!DataManager.isLinkUp()) {
            failOnDisconnect()
            return@Runnable
        }
        // The interval ran out with the link still up, so the package it was pacing counts as
        // sent. No ticket means it was dropped, and confirmPendingPackage finds nothing to count.
        confirmPendingPackage()
        sendNextPackage()
    }

    private fun sendNextPackage() {
        // V2: a copy-header may be queued after the RS slot that was just confirmed.
        if (data.version == FileTransferVersion.V2 && v2PendingCopyLevel > 0) {
            sendV2HeaderCopy(v2PendingCopyLevel)
            v2PendingCopyLevel = 0
            resetSendTimer()
            return
        }
        // Every package has been queued and the last one's TxEnd (or interval) has now come:
        // that, not the moment the last package was queued, is when the send is over. Finishing
        // at queue time would settle the row before the last package had gone out.
        if (current.toInt() >= mutablePackagesMap.size && mutablePackagesMap.isNotEmpty()) {
            finishSending()
            return
        }
        mutablePackagesMap[current]?.let { pkg ->
            if (data.version == FileTransferVersion.V2) sendPackageV2(pkg) else sendPackage(pkg)
        } ?: run {
            pendingTicket = null
            pendingPackageIndex = null
        }
        current += 1f
        resetSendTimer()
        updateStep(mutablePackagesMap.size)
    }

    /**
     * Counts the package [pendingTicket] was registered for as sent, and records it on the row.
     * Called by whichever of its TxEnd and its interval timer claimed the ticket — never after a
     * lost link, which removes the timer and claims the outcome first.
     */
    private fun confirmPendingPackage() {
        // Settled already (a disconnect decided it from what had gone out by then): a TxEnd or
        // a timer that was already queued must not move the count past that decision.
        if (terminalOutcomeClaimed.get()) return
        val index = pendingPackageIndex ?: return
        pendingPackageIndex = null
        if (index == START_PACKAGE_INDEX) startConfirmed.set(true) else confirmedIndices.add(index)
        recordProgress()
    }

    /**
     * Whether the receiver can end up with the whole file from what has really gone out: the start
     * package, and few enough of the rest missing that [ReedSolomon] can rebuild them — exactly,
     * block by block. With no parity, every package.
     */
    private fun isDelivered(): Boolean {
        if (data.version == FileTransferVersion.V2) {
            if (v2TotalSlots == 0) return false
            val missing = HashSet<Int>()
            if (!startConfirmed.get()) missing.add(0)
            for (i in 1 until v2TotalSlots) { if (i !in confirmedIndices) missing.add(i) }
            return reedSolomon?.canRecover(missing) ?: missing.isEmpty()
        }
        if (!startConfirmed.get() || totalPackages == 0) return false
        val missing = (0 until totalPackages).filterNotTo(HashSet()) { it in confirmedIndices }
        return reedSolomon?.canRecover(missing) ?: missing.isEmpty()
    }

    /**
     * The progress written to the row, for the startup sweep to settle a send this process died
     * in. A count cannot be exact the way [isDelivered] is — losses concentrated in one block can
     * defeat a total that looks sufficient — so [SendProgress.partsNeeded] is chosen to err
     * towards FAILED: a cut-short send loses its TAIL, and a tail up to the smallest block's
     * parity always decodes; and once any package was dropped mid-send, every package is needed.
     */
    private fun currentProgress(): SendProgress {
        val tolerated = if (packagesDropped > 0) 0 else reedSolomon?.minBlockParity() ?: 0
        return SendProgress(
            partsSent = confirmedIndices.size + if (startConfirmed.get()) 1 else 0,
            partsNeeded = 1 + totalPackages - tolerated,
        )
    }

    /**
     * Writes [currentProgress] onto the SENDING row. Serialized by [progressWrites], and the count
     * is read inside the lock, so writes land in order and the last one carries the latest count.
     * A lost write only makes a later sweep count fewer packages — it errs towards FAILED.
     */
    private fun recordProgress() {
        val id = messageId ?: return
        val attachment = savedAttachment ?: return
        // At most one write per PROGRESS_WRITE_MIN_MS: a package goes out every 140 ms at the
        // fastest preset, and each write is a database round trip for a figure only the startup
        // sweep reads. A skipped write only leaves the sweep an older, lower count — it errs
        // towards FAILED, as a lost write already did. The count that makes the send deliverable
        // is always written, so a process that dies after it is settled SENT.
        val now = SystemClock.elapsedRealtime()
        val progress = currentProgress()
        if (!progress.isComplete && now - lastProgressWriteMs < PROGRESS_WRITE_MIN_MS) return
        lastProgressWriteMs = now
        CoroutineScope(Dispatchers.IO).launch {
            progressWrites.withLock {
                try {
                    DataManager.getAppRepo()
                        .updateSendProgress(id, attachment.copy(sendProgress = currentProgress()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (logOnce.first("progress-write-failed")) StardustLog.e(LOG_TAG, "Could not record send progress", e)
                }
            }
        }
    }

    /**
     * Ticket for the package just queued: if its TxEnd beats the interval, cancel the timer
     * FIRST and then send the next package, on the handler's thread like the timer itself.
     */
    private fun registerTxTicket(radio: Carrier) {
        var ticket: TxEndGate.Ticket? = null
        // TxEnd only: a TXFinish says the radio's queue emptied, not that this package went out.
        ticket = TxEndGate.register(radio, sendInterval, releasedByFinish = false) {
            handler.post {
                if (cancelled.get() || pendingTicket !== ticket) return@post
                removeSendTimer()
                // The radio reported this package transmitted.
                confirmPendingPackage()
                sendNextPackage()
            }
        }
        pendingTicket = ticket
    }

    /** The send is over: a TxEnd still to come must not send anything. */
    private fun releaseTxTicket() {
        pendingTicket?.claimByTimeout()
        pendingTicket = null
    }

    /**
     * Kicks off the file send. The returned [Deferred] resolves to `true`
     * after [saveLocalMessages] has finished persisting the local
     * [MessageEntity], `false` if persistence failed. Callers that don't
     * care about the local-save outcome can simply ignore the returned value.
     */
    fun sendFile(onFileStatusChange: OnFileStatusChange): Deferred<Boolean> {
        this.onFileStatusChange = onFileStatusChange
        val fileList = listOf(data.file)
        val numOfPackages = calculateNumOfPackages(fileList, data.stardustAPIPackage.spare)
        totalPackages = numOfPackages

        // Refused up front rather than left to the start package's `require`, which used to
        // throw seconds into the preparation and surface as a generic ERROR on a row the
        // host had already been showing as sending. No row is written, so TOO_LARGE is
        // never persisted — see its KDoc. Checked on the actual spare, not the resilience
        // setting: this is what would go on the wire.
        // V2 doesn't know the slot count until after compression — checked inside the V2 branch.
        if (data.version != FileTransferVersion.V2 && numOfPackages > MAX_TOTAL_PACKAGES) {
            StardustLog.w(LogType.FILES, LOG_TAG, "send refused: $numOfPackages packages exceeds $MAX_TOTAL_PACKAGES")
            failTransfer(FileReceiver.FileFailure.TOO_LARGE)
            return CompletableDeferred(false)
        }

        logOnce.reset()
        StardustLog.i(LogType.FILES, LOG_TAG, "send started: $numOfPackages package(s), ${data.stardustAPIPackage.spare} parity")

        this.onFileStatusChange?.startSending(data)
        return CoroutineScope(Dispatchers.IO).async {
            // Persist the row FIRST: everything below can fail, and a failure needs a
            // row to be recorded on.
            val saved = saveLocalMessages()
            // saveLocalMessages has already read the lazy size off this IO coroutine; from here
            // on every callback tells the host how big the file is and which row it fills, as a
            // receive's does.
            data = data.copy(originalSize = originalSize, messageId = messageId)
            // Raised after messageId is written and before `cancelled` is read, which is
            // the other half of the handshake in stopSendingPackages().
            localRowSettled.set(true)
            if (saved) announceMessageSaved()

            // The host has been showing a progress ring since startSending() above, so a
            // cancel can land anywhere in the preparation below — and until the timer is
            // posted there is nothing for stopSendingPackages() to remove. Each step
            // therefore asks first, and the first one also carries the cancel onto the
            // row that saveLocalMessages() has only just created.
            if (abortedByCancel()) return@async saved
            // Failed while the row was being written: record it on the row now, and send nothing.
            if (recordDeferredFailure()) return@async saved

            // No radio connected: nothing is queued — a package left in the queue would go out
            // on the next link — and the row, already written, is failed DISCONNECTED so the
            // attempt shows with its reason. Checked after the row exists so there is one.
            if (!DataManager.isLinkUp()) {
                StardustLog.w(LogType.FILES, LOG_TAG, "file not sent: no radio connected")
                failTransfer(FileReceiver.FileFailure.DISCONNECTED)
                return@async saved
            }

            val started = try {
                if (data.version == FileTransferVersion.V2) {
                    // ── V2 (ST1) path ──────────────────────────────────────────────────────
                    val rawBytes = data.file.readBytes()
                    if (preparationStopped()) return@async saved
                    val (compressed, encodingWireBits) = compressForV2(rawBytes, data.file.extension)
                    val (dataChunks, padding) = splitIntoChunksV2(compressed)
                    val headerVector = buildHeaderVectorV2(encodingWireBits, padding)
                    val spare = packageNumToAdd(dataChunks.size, SharedPreferencesUtil.getResilience().value)
                    val allSlots = createSparePackagesV2(headerVector, dataChunks, spare)
                    v2TotalSlots = allSlots.size
                    v2ParityCount = spare
                    totalPackages = v2TotalSlots
                    if (allSlots.size > MAX_TOTAL_PACKAGES) {
                        StardustLog.w(LogType.FILES, LOG_TAG, "V2 send refused: ${allSlots.size} slots exceeds $MAX_TOTAL_PACKAGES")
                        failTransfer(FileReceiver.FileFailure.TOO_LARGE)
                        return@async saved
                    }
                    if (preparationStopped()) return@async saved
                    StardustLog.i(LogType.FILES, LOG_TAG,
                        "V2: ${dataChunks.size} data chunk(s), $spare parity, ${allSlots.size} total slots, encodingBits=$encodingWireBits")
                    // Map keys 0..N-2 → RS slots 1..N-1 (slot 0 / header sent via createStartPackageV2).
                    val pkgMap = mutableMapOf<Float, StardustFilePackage>()
                    for (i in 1 until allSlots.size) {
                        pkgMap[(i - 1).toFloat()] = StardustFilePackage(
                            current = i - 1,
                            data = allSlots[i],
                            isLast = i == allSlots.size - 1
                        )
                    }
                    val startSent = createStartPackageV2(headerVector)
                    if (startSent) {
                        mutablePackagesMap.clear()
                        mutablePackagesMap.putAll(pkgMap)
                        announcePreparationOver()
                        resetSendTimer()
                    }
                    startSent
                } else {
                    // ── V1 (STR) path ──────────────────────────────────────────────────────
                    var packages = createPackages(fileList)
                    if (preparationStopped()) return@async saved
                    // Nothing to send. Left to run, the timer walked past an empty map forever and
                    // the send never finished; failed here, the row says so.
                    if (packages.isEmpty()) {
                        StardustLog.w(LogType.FILES, LOG_TAG, "file not sent: it is empty")
                        failTransfer(FileReceiver.FileFailure.ERROR)
                        return@async saved
                    }

                    val startSent = if (data.stardustAPIPackage.spare > 0) {
                        // Reed-Solomon over every package of the file: seconds of work for an
                        // image, and the likeliest place for a cancel to land.
                        val dataWithSpare = createSparePackages(packages, data.stardustAPIPackage.spare)
                        packages = dataWithSpare.first
                        if (preparationStopped()) return@async saved
                        createStartPackage(totalPackages = numOfPackages, spareData = dataWithSpare.second)
                    } else {
                        createStartPackage(totalPackages = numOfPackages, spareData = 0)
                    }

                    if (startSent) {
                        getRandomMisses(data.stardustAPIPackage.spare, numOfPackages)
                        mutablePackagesMap.clear()
                        mutablePackagesMap.putAll(packages)
                        announcePreparationOver()
                        resetSendTimer()
                    }
                    startSent
                }
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Error preparing file send", e)
                StardustLog.d(LogType.FILES, LOG_TAG, "Error preparing file send for ${data.file.name}")
                false
            }

            // No start package means the receiver never learns a transfer is coming, so
            // no package that follows could be assembled into a file — fail it here
            // rather than let the timer march through packages nothing will accept. A
            // cancel is not that: it settles the row itself, so it must not fail it too.
            if (!started && !cancelled.get()) failTransfer(FileReceiver.FileFailure.ERROR)

            saved
        }
    }

    /**
     * Whether a cancel has landed — and, if it has, makes sure it is recorded before the
     * caller walks away. Called at each point in the preparation that would otherwise
     * carry the send forward.
     *
     * Recording here rather than leaving it to [stopSendingPackages] is what covers a
     * cancel that arrived while [saveLocalMessages] was still running: it had no row id
     * to write to, so the write is ours to do. [cancelRecorded] keeps that from
     * duplicating the canceller's own write.
     */
    private fun abortedByCancel(): Boolean {
        if (!cancelled.get()) return false
        recordCancellation(cancellationSnapshot())
        return true
    }

    /**
     * Whether the preparation must stop here: cancelled ([abortedByCancel] records it), or
     * already settled some other way — a disconnect that failed the send mid-preparation. A
     * settled send queues nothing: the start package going out after the host was told the send
     * failed is a file arriving that its sender shows as failed.
     */
    private fun preparationStopped(): Boolean = abortedByCancel() || terminalOutcomeClaimed.get()

    /**
     * The send coroutine's half of the [failureWithoutRow] handshake, once the row exists (or
     * could not be written). True if there was a failure to record — the send is over.
     */
    private fun recordDeferredFailure(): Boolean {
        val failure = failureWithoutRow ?: return false
        recordFailure(failure)
        return true
    }

    /**
     * How far the send has got right now, for a cancel landing at this moment. Read from
     * the live counters, so it is only meaningful before [stopSendingPackages] resets
     * them — which is why the canceller takes its own snapshot first.
     */
    private fun cancellationSnapshot(): FileTransferCancellation = FileTransferCancellation.of(
        dataPackagesSent = dataPackagesSent,
        sparePackagesSent = sparePackagesSent,
        dataPackages = mutablePackagesMap.size - parityIndices.size,
        sparePackages = parityIndices.size,
    )

    /**
     * Writes [cancellation] onto the local message row and tells the host, at most once
     * per sender. With no row to write to — [saveLocalMessages] itself failed — the host
     * is still told, so the transfer does not simply go quiet.
     */
    private fun recordCancellation(cancellation: FileTransferCancellation) {
        if (!cancelRecorded.compareAndSet(false, true)) return

        val id = messageId
        if (id == null) {
            StardustLog.w(LogType.FILES, LOG_TAG, "Send cancelled with no local message row to record it on")
            onFileStatusChange?.cancelledSending(data, cancellation)
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                DataManager.getAppRepo().markFileSendCancelled(id, cancellation)
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Error recording send cancellation on message $id", e)
            }
            // After the write, for the same reason as failedSending.
            onFileStatusChange?.cancelledSending(data, cancellation)
        }
    }

    /**
     * User-requested cancel — NOT a failure. The row is written as
     * [MessageState.CANCELLED] with no failure reason, carrying instead how far the send
     * had got: whether the parity tail had started going out decides whether the
     * receiver can still end up with the file.
     *
     * Claiming the terminal outcome is also what keeps a disconnect arriving after the
     * cancel from rewriting the row as a failed transfer — and what makes cancelling a
     * send that just finished a no-op on the row.
     */
    fun stopSendingPackages() {
        // Raised before anything else is read, and in particular before messageId below:
        // the send coroutine writes messageId and then checks this flag, so between the
        // two of us the cancel is always seen by at least one — never dropped by both.
        cancelled.set(true)

        val claimed = terminalOutcomeClaimed.compareAndSet(false, true)
        // Snapshot before the counters are reset below.
        val cancellation = cancellationSnapshot()

        removeSendTimer()
        releaseTxTicket()
        sendingPercentage = 0
        current = 0f
        packagesSent = 0
        dataPackagesSent = 0
        sparePackagesSent = 0
        isComplete = false
        sendInterval = DEFAULT_SEND_INTERVAL_MS

        // stopSending() stays the immediate "it stopped now" signal, raised before the
        // write like it always was.
        onFileStatusChange?.stopSending(data)

        if (!claimed) {
            // Already finished or already failed — the cancel came too late to be the
            // outcome, so the row keeps what it has.
            StardustLog.d(LogType.FILES, "FileUpload", "cancel ignored: ${data.file.name} had already settled")
            return
        }

        logRepeats()
        StardustLog.w(
            LogType.FILES, "FileUpload",
            "send cancelled: phase=${cancellation.phase} " +
                "data=${cancellation.dataPackagesSent}/${cancellation.dataPackages} " +
                "spare=${cancellation.sparePackagesSent}/${cancellation.sparePackages} msgId=$messageId",
        )

        if (!localRowSettled.get()) {
            // saveLocalMessages() has not returned yet, so there is no row to mark — and
            // the row it is about to insert would otherwise be left reading as a
            // normally-sent file. Leave it to the send coroutine: it raises
            // localRowSettled and then reads `cancelled`, so having seen it unraised here
            // guarantees it sees the cancel and records it.
            StardustLog.d(LogType.FILES, "FileUpload", "cancel landed before the local row existed — the send coroutine will record it")
            return
        }

        recordCancellation(cancellation)
    }

    /**
     * `updateStep(0)` the moment the start package is queued — the documented end of the
     * preparation phase. Between `startSending` and the first `updateStep` the host knows
     * only that the send is being built (saving, packetizing, parity); without this the
     * first step came one whole package interval after the start package had already gone
     * out, so a host showing "preparing" kept showing it while the transfer was on air.
     *
     * Posted to [handler] so it arrives on the same (main) thread as every later step,
     * and ahead of the first package's timer, which [resetSendTimer] posts with a delay.
     * Re-checks [cancelled] and [terminalOutcomeClaimed] there: a cancel or a failure
     * (a disconnect, say) landing in between must not be followed by a step.
     */
    private fun announcePreparationOver() {
        handler.post {
            if (cancelled.get() || terminalOutcomeClaimed.get()) return@post
            onFileStatusChange?.updateStep(data, 0)
        }
    }

    /**
     * Tells the host the row exists, with [data] now carrying its id — while the send is still
     * being built, so a host can tie its "preparing" state to the row rather than wait for the
     * first step, which ends preparing.
     *
     * Posted to [handler] like [announcePreparationOver], which it therefore always precedes,
     * and with the same re-check: a cancel or failure landing in between is not followed by it.
     */
    private fun announceMessageSaved() {
        handler.post {
            if (cancelled.get() || terminalOutcomeClaimed.get()) return@post
            onFileStatusChange?.messageSaved(data)
        }
    }

    private fun updateStep(numOfPackages: Int) {
        sendingPercentage = ((current.toDouble() / numOfPackages) * 100).toInt()
        onFileStatusChange?.updateStep(data, sendingPercentage)
        // 100% means every package is queued, not that the send is over: it finishes once the
        // last package's TxEnd or interval comes — see sendNextPackage.
    }

    private fun getRandomMisses(spare: Int, numOfPackages: Int): List<Int> {
        randomMisses = (0 until numOfPackages).shuffled().take(spare).toMutableSet()
        StardustLog.d(LogType.FILES, LOG_TAG, "randomMisses: $randomMisses")
        return randomMisses.toList()
    }

    /**
     * Persist the locally-stored copy of the file + the corresponding
     * [MessageEntity]. Returns `true` once the message entity has been
     * written successfully, `false` if persistence threw.
     *
     * Also remembers the new row's id in [messageId] — that is what a later failure is
     * recorded on, so this must run before the first package goes out.
     */
    private suspend fun saveLocalMessages(): Boolean {
        val destDir = File(StardustStorage.chatDir(data.chatId), "files").also { it.mkdirs() }
        val destFile = File(destDir, data.file.name)

        // Try to copy the source into the chat-local directory. We do this in a
        // dedicated try/catch so that a failed copy does NOT prevent us from
        // persisting the MessageEntity — the message must still be saved even
        // if the file vanished or is on a path we cannot read directly.
        val copyOk = copySourceToLocal(destFile)

        val localFile = if (copyOk) destFile else data.file
        val subtype = data.fileType.toAttachmentType()
        val attachment = MessageExtraData.Attachment(
            title = data.file.name,
            // Fall back to the original path if the local copy
            // failed; UI can still try to open it directly.
            path = localFile.absolutePath,
            subtype = subtype,
            // Parse the contact CSV once here so the conversation UI
            // renders from the summary without re-reading the file.
            fileSummary = FileUtils.buildFileSummary(localFile, subtype),
            // The figure the start package will carry, so both ends' rows agree.
            originalSize = originalSize.takeIf { it > 0 }?.toLong(),
            // Resolved the way createStartPackage resolves it moments later, so the row names the
            // RD the transfer goes out on; keep the two calls alike. Set here rather than on the
            // saved row: every progress write rewrites the row from this attachment.
            deliveryRd = getRadioToSend(
                functionalityType = data.fileType.relatedFunctionalityType(),
                carrier = data.stardustAPIPackage.carrier,
            )?.toDeliveryRd(),
        )
        return try {
            // SENDING until the send settles it — by finishing, by a disconnect deciding from
            // what had gone out, or by the startup sweep reading the progress written below.
            // The parity plan is not known yet (it is built after this row exists), so the
            // first progress assumes every package is needed; the first package to go out
            // rewrites it with the real figure.
            messageId = DataManager.getAppRepo().saveMessage(
                MessageEntity(
                    chatId = data.chatId,
                    senderID = data.stardustAPIPackage.senderId,
                    receiverID = data.stardustAPIPackage.receiverId,
                    state = MessageState.SENDING,
                    extraData = attachment.copy(
                        sendProgress = SendProgress(partsSent = 0, partsNeeded = 1 + totalPackages),
                    ),
                ))
            savedAttachment = attachment
            messageId != null
        } catch (e: CancellationException) {
            // Rethrown, never logged: cancellation is this coroutine being told to stop, not a
            // database error. Reporting it as a failed save would tell the caller the transfer
            // could not start, when in fact it was called off.
            throw e
        } catch (e: Exception) {
            StardustLog.e(LOG_TAG, "Error persisting MessageEntity for the sent file", e)
            false
        }
    }

    /**
     * Copy [data.file] into [destFile] for the given [data.fileType].
     *
     * `data.file` is a [java.io.File] but on Android the underlying path may
     * not actually be readable via [java.io.FileInputStream]:
     *  - URI-derived paths from SAF / MediaStore (`/document/image:1234`)
     *  - cache files reaped between picker and send
     *  - paths in another app's private storage
     *
     * We try, in order:
     *   1. Direct file stream (works for normal app-private / public files).
     *   2. ContentResolver via `Uri.fromFile(...)` (works for some paths).
     *
     * @return true on success, false if the source could not be opened — in
     *         which case we log a diagnostic and let the caller decide.
     */
    private fun copySourceToLocal(destFile: File): Boolean {
        val src = data.file
        return try {
            when (data.fileType) {
                FileType.Image -> {
                    openSourceStream(src)?.use { input ->
                        destFile.outputStream().use { input.copyTo(it) }
                    } ?: run {
                        logUnreadableSource(src)
                        return false
                    }
                }
                FileType.File, FileType.Contact -> {
                    // Both are gzip-compressed text payloads (a contact is a CSV),
                    // so decompress the source into the local copy.
                    if (!src.exists() || !src.canRead()) {
                        logUnreadableSource(src)
                        return false
                    }
                    decompressTextFile(src, destFile)
                }
            }
            true
        } catch (e: Exception) {
            StardustLog.e(LOG_TAG, "Error copying source file locally", e)
            StardustLog.d(LogType.FILES, LOG_TAG, "Error copying source file locally: ${src.absolutePath}")
            false
        }
    }

    /** Returns an [java.io.InputStream] for [src] or null if unreadable. */
    private fun openSourceStream(src: File): java.io.InputStream? {
        // Path 1: real filesystem file.
        if (src.exists() && src.canRead()) {
            return runCatching { src.inputStream() }.getOrNull()
        }
        // Path 2: try ContentResolver in case the File is a thin wrapper around
        // a content-URI-derived path. android.net.Uri.fromFile expects a real
        // path so this only helps when the path *is* a valid file but read
        // permissions are odd.
        return runCatching {
            DataManager.appContext.contentResolver.openInputStream(android.net.Uri.fromFile(src))
        }.getOrNull()
    }

    private fun logUnreadableSource(src: File) {
        StardustLog.w(
            LogType.FILES, LOG_TAG,
            "Source file unreadable: exists=${src.exists()} canRead=${src.canRead()} " +
                "length=${runCatching { src.length() }.getOrDefault(-1L)}"
        )
    }

    /**
     * The file's size before it was gzipped, for the start package. File and Contact arrive here
     * already gzipped by the host, so the size is counted by decompressing — the gzip trailer's
     * own size field is only the size mod 2^32 and only covers the last member. An image is not
     * compressed: its size is its length. 0 (unknown) when it cannot be read or does not fit the
     * field's 3 bytes; a send is never failed over this figure, which only informs the receiver.
     */
    private fun computeOriginalSize(): Int {
        val src = data.file
        val size = try {
            when {
                // V2: the host passes the raw file; the SDK compresses internally.
                data.version == FileTransferVersion.V2 -> src.length()
                data.fileType == FileType.Image -> src.length()
                else -> GZIPInputStream(src.inputStream()).use { gzis ->
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val read = gzis.read(buffer)
                        if (read < 0) break
                        total += read
                        // Past what the field can carry the exact figure no longer matters.
                        if (total > StardustFileStartPackage.MAX_ORIGINAL_SIZE) break
                    }
                    total
                }
            }
        } catch (e: Exception) {
            // Not a send failure: the payload goes out regardless, and a broken gzip is the
            // receiver's to report when it decompresses. The start package says "unknown".
            StardustLog.w(LogType.FILES, LOG_TAG, "original size unknown: ${e.javaClass.simpleName}")
            return 0
        }
        return if (size in 0..StardustFileStartPackage.MAX_ORIGINAL_SIZE.toLong()) size.toInt() else 0
    }

    private fun first50BytesUtf8(input: String): String {
        val utf8 = input.toByteArray(Charsets.UTF_8)
        if (utf8.size <= 50) return input

        // Take only the first 50 bytes
        val cut = utf8.copyOf(50)

        // Now we need to avoid splitting a multi-byte char.
        // We trim invalid trailing bytes.
        var end = cut.size
        while (end > 0) {
            val tryString = try {
                String(cut.copyOf(end), Charsets.UTF_8)
            } catch (e: Exception) {
                null
            }
            if (tryString != null) {
                return tryString
            }
            end--
        }

        return "" // fallback, should never happen
    }

    private fun first48BytesUtf8(input: String): String {
        val utf8 = input.toByteArray(Charsets.UTF_8)
        if (utf8.size <= 48) return input
        var end = 48
        while (end > 0) {
            val tryString = try { String(utf8.copyOf(end), Charsets.UTF_8) } catch (e: Exception) { null }
            if (tryString != null) return tryString
            end--
        }
        return ""
    }

    /**
     * Queues the transfer's opening package, which is what tells the receiver a file is
     * coming and how many packages it will be. Returns false when there is no radio to
     * send on or no local address yet — in both cases nothing was queued and the
     * transfer cannot happen at all.
     */
    private fun createStartPackage(totalPackages: Int, spareData: Int): Boolean {
        val fileName = first50BytesUtf8(data.file.nameWithoutExtension)
        val fileEnding = data.file.extension

        val fileStart = StardustFileStartPackage(type = data.fileType.bitCode, total = totalPackages, data.stardustAPIPackage.spare, spareData, fileEnding, fileName, originalSize)

        // saveLocalMessages records the same resolution on the row; keep the two calls alike.
        val radio = getRadioToSend(functionalityType = data.fileType.relatedFunctionalityType(), carrier = data.stardustAPIPackage.carrier)
            ?: return false

        DataManager.getClientConnection().let {
            val (appId, _) = requireLocalSrcDst() ?: return false


            val bytes = "STR".toByteArray()
            var dataToSend : Array<Int> = arrayOf()
            dataToSend = dataToSend.plus(StardustPackageUtils.byteArrayToIntArray(bytes).size + fileStart.toArrayInt().size)
            dataToSend = dataToSend.plus(StardustPackageUtils.byteArrayToIntArray(bytes))
            dataToSend = dataToSend.plus(fileStart.toArrayInt())

            val fileStartMessage = StardustPackageUtils.getStardustPackage(
                source = appId,
                destination = data.stardustAPIPackage.receiverId,
                stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
                data = dataToSend)
            fileStartMessage.stardustControlByte.stardustDeliveryType = radio.deliveryType
            // START opens the transfer, so MESSAGE: only the final data package carries LAST.
            // Set explicitly, never left to the opcode default: getStardustPackage hands out the
            // SEND_FILE enum's one shared control byte, whose default is LAST.
            fileStartMessage.stardustControlByte.stardustPartType = StardustControlByte.StardustPartType.MESSAGE
            pendingPackageIndex = START_PACKAGE_INDEX
            registerTxTicket(radio)
            it.addMessageToQueue(fileStartMessage)
        }
        return true
    }

    private fun createSparePackages(
        packages: Map<Float, StardustFilePackage>,
        spare: Int
    ): Pair<Map<Float, StardustFilePackage>, Int> {
        val reed = ReedSolomon(totalDataPackets = packages.size, totalParityPackets = spare)
        // Kept: its block plan is what decides whether a cut-short send still decodes.
        reedSolomon = reed
        // Which of the encoded packages carry parity — asked of the encoder, since with
        // more than one block they are not the tail. Used to tell a cancel that landed
        // before any parity went out from one that landed while it was going out.
        parityIndices = reed.parityIndices()
        val dataList = packages.map { it.value.data }.toMutableList()

        var paddingAdded = 0
        if (dataList.isNotEmpty()) {
            val lastIndex = dataList.lastIndex
            val originalSize = dataList[lastIndex].size
            if (originalSize < FILE_CHUNK_SIZE) {
                paddingAdded = FILE_CHUNK_SIZE - originalSize
                dataList[lastIndex] = dataList[lastIndex].copyOf(FILE_CHUNK_SIZE)
            }
        }

        val newArray = reed.encode(dataList)
        val fileList = newArray.withIndex().associate { (index, data) ->
            index.toFloat() to StardustFilePackage(
                current = index,
                data = data,
                isLast = index == newArray.lastIndex
            )
        }

        return fileList to paddingAdded
    }

    private fun createPackages(files: List<File>): Map<Float, StardustFilePackage> {
        var packageIndex = 0
        val bittelFileList = mutableMapOf<Float, StardustFilePackage>()

        for ((fileIndex, file) in files.withIndex()) {
            val fileBytes = file.readBytes()
            StardustLog.d(LogType.FILES, "FileUpload","fileBytes: ${fileBytes.size}")

            var offset = 0
            while (offset < fileBytes.size) {
                val chunk = fileBytes.copyOfRange(offset, minOf(offset + FILE_CHUNK_SIZE, fileBytes.size))
                val isLast = (offset + FILE_CHUNK_SIZE >= fileBytes.size) && (fileIndex == files.lastIndex)

                bittelFileList[packageIndex.toFloat()] = StardustFilePackage(
                    current = packageIndex,
                    data = chunk,
                    isLast = isLast
                )
                StardustLog.d(LogType.FILES, "FileUpload") { "chunk: ${chunk.size}, isLast: $isLast" }

                offset += FILE_CHUNK_SIZE
                packageIndex++
            }
        }

        StardustLog.d(LogType.FILES, "FileUpload","Total packages created: ${bittelFileList.size}")
        return bittelFileList
    }

    // ─── V2 (ST1) send helpers ─────────────────────────────────────────────────

    /**
     * Compresses [raw] according to V2 rules and returns (compressed bytes, encodingWireBits).
     *
     * Wire encoding bits (category byte bits[7:5]):
     *   0 = gzip or raw (IMAGE)
     *   1 = PigN — payload is [method(1 byte)] + [PigN compressed bytes]
     *       The method byte lets the receiver decompress without knowing the PigN version.
     *       Stardust_Core rejects encoding > 1, so all PigN variants map to encoding 1.
     */
    private fun compressForV2(raw: ByteArray, ext: String): Pair<ByteArray, Int> {
        // Images with encoding 0 mean "raw", never gzip — a receiver that predates PigN-for-images
        // reads encoding 0 on an IMAGE as raw bytes. So every image fallback below stays raw.
        val isImage = data.fileType == FileType.Image
        return if (data.usePign || isImage) {
            try {
                val packed = PigN.compress(raw, ext.ifEmpty { null })
                val dataWithMethod = ByteArray(packed.data.size + 1)
                dataWithMethod[0] = packed.method.toByte()
                packed.data.copyInto(dataWithMethod, 1)
                Pair(dataWithMethod, 1)
            } catch (e: Exception) {
                StardustLog.w(LogType.FILES, LOG_TAG, "PigN failed, falling back to ${if (isImage) "raw" else "gzip"}: ${e.javaClass.simpleName}")
                if (isImage) Pair(raw, 0) else Pair(gzipCompressBytes(raw), 0)
            }
        } else {
            Pair(gzipCompressBytes(raw), 0)
        }
    }

    private fun gzipCompressBytes(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private fun splitIntoChunksV2(bytes: ByteArray): Pair<List<ByteArray>, Int> {
        if (bytes.isEmpty()) return Pair(emptyList(), 0)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            chunks.add(bytes.copyOfRange(offset, minOf(offset + FILE_CHUNK_SIZE_V2, bytes.size)))
            offset += FILE_CHUNK_SIZE_V2
        }
        val padding = FILE_CHUNK_SIZE_V2 - chunks.last().size
        if (padding > 0) chunks[chunks.lastIndex] = chunks.last().copyOf(FILE_CHUNK_SIZE_V2)
        return Pair(chunks, padding)
    }

    private fun buildHeaderVectorV2(encodingWireBits: Int, padding: Int): ByteArray {
        val hv = ByteArray(58)
        val contentTypeBits = when (data.fileType) {
            FileType.File    -> 0
            FileType.Image   -> 1
            FileType.Contact -> 2
        }
        hv[0] = ((encodingWireBits shl 5) or (contentTypeBits and 0x1F)).toByte()
        hv[1] = padding.toByte()
        val extBytes = data.file.extension.toByteArray(Charsets.UTF_8).copyOf(5)
        for (i in 0 until 5) hv[2 + i] = extBytes[i]
        val nameBytes = first48BytesUtf8(data.file.nameWithoutExtension).toByteArray(Charsets.UTF_8).copyOf(48)
        for (i in 0 until 48) hv[7 + i] = nameBytes[i]
        val sz = originalSize.coerceIn(0, 0xFFFFFF)
        hv[55] = ((sz shr 16) and 0xFF).toByte()
        hv[56] = ((sz shr 8) and 0xFF).toByte()
        hv[57] = (sz and 0xFF).toByte()
        return hv
    }

    /**
     * Builds and queues the ST1 header wire packet (RS slot 0). Sets [v2HeaderWirePacket]
     * so copy-headers can be sent later.
     */
    private fun createStartPackageV2(headerVector: ByteArray): Boolean {
        val radio = getRadioToSend(
            functionalityType = data.fileType.relatedFunctionalityType(),
            carrier = data.stardustAPIPackage.carrier
        ) ?: return false
        val (appId, _) = requireLocalSrcDst() ?: return false
        val wirePacket = IntArray(63)
        wirePacket[0] = 62
        wirePacket[1] = 0x53; wirePacket[2] = 0x54; wirePacket[3] = 0x31  // "ST1"
        for (i in 0 until 58) wirePacket[4 + i] = headerVector[i].toInt() and 0xFF
        wirePacket[62] = 0  // fresh header, copy=0
        v2HeaderWirePacket = wirePacket
        val msg = StardustPackageUtils.getStardustPackage(
            source = appId,
            destination = data.stardustAPIPackage.receiverId,
            stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
            data = wirePacket.toTypedArray()
        )
        msg.stardustControlByte.stardustDeliveryType = radio.deliveryType
        msg.stardustControlByte.stardustPartType = StardustControlByte.StardustPartType.MESSAGE
        pendingPackageIndex = START_PACKAGE_INDEX
        registerTxTicket(radio)
        DataManager.getClientConnection().addMessageToQueue(msg)
        return true
    }

    /**
     * RS-encodes [headerVector] (slot 0) + [dataChunks] (slots 1..K-1) with [spare] parity
     * symbols. Returns all N = K + P slots; slot 0 == [headerVector] (systematic encoding).
     */
    private fun createSparePackagesV2(
        headerVector: ByteArray,
        dataChunks: List<ByteArray>,
        spare: Int
    ): List<ByteArray> {
        val dataSlots = listOf(headerVector) + dataChunks
        val reed = ReedSolomon(totalDataPackets = dataSlots.size, totalParityPackets = spare)
        reedSolomon = reed
        parityIndices = reed.parityIndices()  // 0-based codeword indices of parity slots
        return reed.encode(dataSlots)
    }

    /**
     * Builds and queues the 63-byte wire packet for one V2 RS data or parity slot.
     * [pkg.current] is the 0-based map key; the 1-based RS index = [pkg.current] + 1.
     * Sets [v2PendingCopyLevel] when this slot's index is a power of 3.
     */
    private fun sendPackageV2(pkg: StardustFilePackage) {
        val rsIndex = pkg.current + 1
        DataManager.getClientConnection().let { conn ->
            val radio = getRadioToSend(
                functionalityType = data.fileType.relatedFunctionalityType(),
                carrier = data.stardustAPIPackage.carrier
            ) ?: run {
                packagesDropped++
                if (logOnce.first("no-radio")) {
                    StardustLog.w(LogType.FILES, "FileUpload", "no radio — dropped V2 slot $rsIndex (total: $packagesDropped)")
                }
                pendingTicket = null
                pendingPackageIndex = null
                recordProgress()
                return
            }
            sendInterval = packetAirtimeMs(radio)
            // Odd-indexed slots carry N; even-indexed slots carry P.
            val meta = if (rsIndex % 2 == 1) v2TotalSlots else v2ParityCount
            val copyLevel = powerOf3Level(rsIndex)
            // This slot is the last wire packet only when it is the last RS slot AND no copy follows.
            val isLastWirePacket = pkg.isLast && copyLevel == 0
            val wirePacket = IntArray(63)
            wirePacket[0] = 62
            wirePacket[1] = (rsIndex shr 8) and 0xFF
            wirePacket[2] = rsIndex and 0xFF
            wirePacket[3] = (meta shr 8) and 0xFF
            wirePacket[4] = meta and 0xFF
            for (i in pkg.data.indices) wirePacket[5 + i] = pkg.data[i].toInt() and 0xFF
            val msg = StardustPackageUtils.getStardustPackage(
                source = data.stardustAPIPackage.senderId,
                destination = data.stardustAPIPackage.receiverId,
                stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
                data = wirePacket.toTypedArray()
            )
            msg.stardustControlByte.stardustDeliveryType = radio.deliveryType
            msg.stardustControlByte.stardustPartType = if (isLastWirePacket) {
                StardustControlByte.StardustPartType.LAST
            } else {
                StardustControlByte.StardustPartType.MESSAGE
            }
            packagesSent++
            // parityIndices holds 0-based codeword indices; RS slot rsIndex = codeword index rsIndex.
            if (rsIndex in parityIndices) sparePackagesSent++ else dataPackagesSent++
            StardustLog.d(LogType.FILES, "FileUpload") { "V2 send slot $rsIndex/$v2TotalSlots" }
            pendingPackageIndex = rsIndex
            registerTxTicket(radio)
            conn.addMessageToQueue(msg)
            if (copyLevel > 0) v2PendingCopyLevel = copyLevel
        }
    }

    /**
     * Re-sends the header packet with [copyLevel] = k (the wire position was 3^k).
     * Copy-headers are not RS slots, so [pendingPackageIndex] is left null — the timer
     * fires, [confirmPendingPackage] is a no-op, and the next slot proceeds normally.
     */
    private fun sendV2HeaderCopy(copyLevel: Int) {
        val wireBase = v2HeaderWirePacket ?: return skipV2HeaderCopy()
        // The copy is the last wire packet when all RS slots have already been sent.
        val isLastWirePacket = current.toInt() >= mutablePackagesMap.size
        val radio = getRadioToSend(
            functionalityType = data.fileType.relatedFunctionalityType(),
            carrier = data.stardustAPIPackage.carrier
        ) ?: run {
            packagesDropped++
            recordProgress()
            return skipV2HeaderCopy()
        }
        sendInterval = packetAirtimeMs(radio)
        val (appId, _) = requireLocalSrcDst() ?: return skipV2HeaderCopy()
        val copyPacket = wireBase.copyOf()
        copyPacket[62] = copyLevel
        val msg = StardustPackageUtils.getStardustPackage(
            source = appId,
            destination = data.stardustAPIPackage.receiverId,
            stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
            data = copyPacket.toTypedArray()
        )
        msg.stardustControlByte.stardustDeliveryType = radio.deliveryType
        msg.stardustControlByte.stardustPartType = if (isLastWirePacket) {
            StardustControlByte.StardustPartType.LAST
        } else {
            StardustControlByte.StardustPartType.MESSAGE
        }
        pendingPackageIndex = null
        registerTxTicket(radio)
        DataManager.getClientConnection().addMessageToQueue(msg)
    }

    /**
     * The copy was not queued, so there is no TxEnd to wait for. Clear the ticket the same way
     * [sendPackageV2] does for a dropped slot. If [pendingTicket] were left pointing at the
     * previous slot's ticket, which is already claimed, the timer would see it claimed, take
     * the step as TxEnd's and stop rescheduling, and the send would neither finish nor fail.
     */
    private fun skipV2HeaderCopy() {
        pendingTicket = null
        pendingPackageIndex = null
    }

    /** Returns k if n == 3^k (k ≥ 1), else 0. */
    private fun powerOf3Level(n: Int): Int {
        if (n < 3) return 0
        var p = 3; var k = 1
        while (p <= n) { if (p == n) return k; p *= 3; k++ }
        return 0
    }

    private fun sendPackage(stardustFilePackage: StardustFilePackage) {
        DataManager.getClientConnection().let {
            val functionalityType = data.fileType.relatedFunctionalityType()
            val radio = getRadioToSend(
                functionalityType = functionalityType,
                carrier = data.stardustAPIPackage.carrier
            ) ?: run {
                // No radio for this package: it is simply never transmitted. The timer
                // keeps walking, so count the loss and let finishSending() decide
                // whether the parity packages can still cover it.
                packagesDropped++
                // Once per transfer: with no RD for the whole send this fired per package. The
                // total is in finishSending's "send incomplete" line and the repeats summary.
                if (logOnce.first("no-radio")) {
                    StardustLog.w(LogType.FILES, "FileUpload","no radio to send on — dropped package (total dropped: $packagesDropped)")
                }
                // Nothing went out, so no TxEnd will come: the timer alone moves on, and
                // there is no package for it to count.
                pendingTicket = null
                pendingPackageIndex = null
                recordProgress() // the drop changes what the sweep may assume is needed
                return
            }
            // Paced at exactly the airtime the estimate quotes, re-read per package so a
            // preset change mid-transfer takes effect on the next one.
            sendInterval = packetAirtimeMs(radio)
            val fileStartMessage = StardustPackageUtils.getStardustPackage(
                source = data.stardustAPIPackage.senderId,
                destination = data.stardustAPIPackage.receiverId,
                stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_FILE,
                data = stardustFilePackage.toArrayInt()
            )
            fileStartMessage.stardustControlByte.stardustDeliveryType = radio.deliveryType
            // Only the final package carries LAST. Both branches are needed: SEND_FILE's default
            // part type is LAST, so setting LAST alone left every package marked final.
            fileStartMessage.stardustControlByte.stardustPartType = if (stardustFilePackage.isLast) {
                StardustControlByte.StardustPartType.LAST
            } else {
                StardustControlByte.StardustPartType.MESSAGE
            }
            packagesSent++
            if (stardustFilePackage.current in parityIndices) sparePackagesSent++
            else dataPackagesSent++
            StardustLog.d(LogType.FILES, "FileUpload") { "send: $packagesSent" }
            pendingPackageIndex = stardustFilePackage.current
            registerTxTicket(radio)
            it.addMessageToQueue(fileStartMessage)
        }
    }

    private fun resetSendTimer() {
        // The preparation coroutine can reach here after a cancel removed the timer;
        // posting again would restart the send the user just stopped.
        if (cancelled.get()) return
        handler.removeCallbacks(runnable)
        handler.postDelayed(runnable, sendInterval)
    }

    /**
     * The timer only. Not removeCallbacksAndMessages(null), which this used to call: that also
     * wiped every other post on [handler] — the host's finishSending among them, so a cancel or a
     * disconnect landing just after a send completed left the host showing it as still sending.
     * The TxEnd posts guard themselves (cancelled, pendingTicket identity).
     */
    private fun removeSendTimer() {
        handler.removeCallbacks(runnable)
    }

    private fun finishSending() {
        sendingPercentage = 0
        removeSendTimer()
        releaseTxTicket()
        current = 0f
        val dropped = packagesDropped
        packagesSent = 0
        dataPackagesSent = 0
        sparePackagesSent = 0
        sendInterval = DEFAULT_SEND_INTERVAL_MS

        // Reed-Solomon lets the receiver rebuild the file from missing packages, up to each
        // block's parity, so losing that many is a complete transfer, not a failure. Beyond
        // it the file cannot be reassembled — the channel swallowed more than the parity
        // budget covers. Decided from what really went out (isDelivered), which counts
        // dropped packages as missing — the same rule a disconnect is settled by.
        if (!isDelivered()) {
            StardustLog.w(LogType.FILES, "FileUpload","send incomplete: $dropped package(s) never went out (parity budget ${data.stardustAPIPackage.spare})")
            failTransfer(FileReceiver.FileFailure.MISSING)
            return
        }

        completeTransfer()
    }

    /**
     * The send delivered its file: settles the row SENT, then tells the host. Runs at most once
     * per sender — the first terminal outcome wins.
     *
     * The host is told after the write, never beside it — the same order as [failTransfer], so
     * a host that answers [OnFileStatusChange.finishSending] by re-reading the conversation finds
     * the row already SENT. The callback is still raised on [handler]'s (main) thread, as it
     * always was.
     */
    private fun completeTransfer() {
        if (!terminalOutcomeClaimed.compareAndSet(false, true)) return
        removeSendTimer()
        releaseTxTicket()
        logRepeats()
        StardustLog.i(LogType.FILES, LOG_TAG, "file sent: ${confirmedIndices.size} of $totalPackages package(s) confirmed")
        isComplete = true
        // Reuse existing handler — do NOT create a new Handler instance here
        handler.postDelayed({ isComplete = false }, 3000)

        val id = messageId
        CoroutineScope(Dispatchers.IO).launch {
            if (id != null) {
                try {
                    // Guarded on SENDING: a peer's ACK that already marked the row keeps it.
                    DataManager.getAppRepo().settleOutgoing(id, MessageState.SENT)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Left SENDING; the startup sweep settles it from the recorded progress.
                    StardustLog.e(LOG_TAG, "Could not record the finished send", e)
                }
            }
            handler.post { onFileStatusChange?.finishSending(data) }
        }
    }

    /**
     * The radio went away mid-send. Settled from what had really gone out by then: if the start
     * package and enough of the rest for the receiver to rebuild the file had — the tail still
     * queued was parity it can do without — the file was delivered and the send is FINISHED;
     * otherwise it failed [FileReceiver.FileFailure.DISCONNECTED]. A package still waiting for
     * its TxEnd when the link dropped is not counted (see [SendProgress]).
     */
    fun failOnDisconnect() {
        // Before anything is read: a timer or TxEnd already queued must not count another
        // package while this decides.
        removeSendTimer()
        if (isDelivered()) {
            StardustLog.w(LogType.FILES, "FileUpload","link lost after the file was delivered — settling as sent")
            completeTransfer()
        } else {
            failTransfer(FileReceiver.FileFailure.DISCONNECTED)
        }
    }

    /**
     * Records the failure on the local message row (state FAILED + the reason merged
     * into its extra_data) and tells the host. Runs at most once per sender — the first
     * terminal outcome wins, so a disconnect cannot re-open a finished send.
     *
     * The row is updated rather than inserted: the outgoing row already exists, written
     * when the send started.
     */
    private fun failTransfer(failure: FileReceiver.FileFailure) {
        if (!terminalOutcomeClaimed.compareAndSet(false, true)) return
        removeSendTimer()
        releaseTxTicket()
        logRepeats()
        StardustLog.w(LogType.FILES, "FileUpload","send failed: reason=$failure msgId=$messageId")

        // Written before localRowSettled is read — the other half is in sendFile.
        failureWithoutRow = failure
        if (messageId == null && !localRowSettled.get()) {
            // The row is still being written; the send coroutine records this on it as soon as
            // it exists, and tells the host then.
            StardustLog.d(LogType.FILES, "FileUpload","failure landed before the local row existed — the send coroutine will record it")
            return
        }
        recordFailure(failure)
    }

    /** One line for the per-package lines [logOnce] held back; called as the send settles. */
    private fun logRepeats() {
        val repeats = logOnce.reset()
        if (repeats.isNotEmpty()) StardustLog.w(LogType.FILES, LOG_TAG, "package lines not repeated: $repeats")
    }

    /** Writes [failure] onto the row and tells the host — once, whoever gets here first. */
    private fun recordFailure(failure: FileReceiver.FileFailure) {
        if (!failureRecorded.compareAndSet(false, true)) return
        val id = messageId
        if (id == null) {
            StardustLog.w(LogType.FILES, LOG_TAG, "Send failed ($failure) with no local message row to record it on")
            onFileStatusChange?.failedSending(data, failure)
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                DataManager.getAppRepo().markFileTransferFailed(id, failure)
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Error recording send failure on message $id", e)
            }
            // Notified after the write, never beside it: a host that answers this by
            // re-reading the conversation would otherwise find the row still unfailed
            // and at its old timestamp.
            onFileStatusChange?.failedSending(data, failure)
        }
    }

    interface OnFileStatusChange {
        fun startSending(data: FileUtils.FileTransferData.Send) {}

        /**
         * The send's conversation row is written: [data] now carries its
         * [FileUtils.FileTransferData.Send.messageId]. Between [startSending] and the first
         * [updateStep], so the send is still being prepared. Not raised when the row could not be
         * written, or when the send was stopped first.
         */
        fun messageSaved(data: FileUtils.FileTransferData.Send) {}

        fun finishSending(data: FileUtils.FileTransferData.Send) {}
        fun stopSending(data: FileUtils.FileTransferData.Send) {}
        fun updateStep(data: FileUtils.FileTransferData.Send, percentage: Int) {}

        /**
         * The send did not deliver its file. The local message row is already marked
         * FAILED with [failure] merged into its extra_data by the time this is called,
         * so re-reading the conversation here is safe. The app owns the wording.
         *
         * Called on a background thread (or, when there was no row to write, on
         * whichever thread reached the failure), so hop to the main thread before
         * touching UI. Default no-op.
         */
        fun failedSending(
            data: FileUtils.FileTransferData.Send,
            failure: FileReceiver.FileFailure,
        ) {}

        /**
         * The send was stopped by the user and recorded as CANCELLED — a cancel is not a
         * failure, so [failedSending] does NOT also fire. [cancellation] says how far it
         * had got, and in particular whether the parity tail had started going out, in
         * which case the receiver may still end up with the file.
         *
         * Fires after [stopSending] and after the row is written, so re-reading the
         * conversation here is safe. Does NOT fire when the cancel arrived too late to
         * change anything — a send that had already finished or failed keeps its
         * outcome. Called on a background thread. Default no-op.
         */
        fun cancelledSending(
            data: FileUtils.FileTransferData.Send,
            cancellation: FileTransferCancellation,
        ) {}
    }

    companion object {

        private const val FILE_CHUNK_SIZE = 60
        private const val FILE_CHUNK_SIZE_V2 = 58

        /** [pendingPackageIndex] for the start package, which has no codeword index. */
        private const val START_PACKAGE_INDEX = -1

        /** Interval before any package has resolved its radio: HR at unknown bandwidth. */
        private val DEFAULT_SEND_INTERVAL_MS = PacketAirtime.FILE.defaultMs(CarrierType.HR)

        /** Least time between two progress writes — see recordProgress. A choice, not a radio fact. */
        private const val PROGRESS_WRITE_MIN_MS = 2_000L

        /**
         * The start package goes out ahead of the [calculateNumOfPackages] count, which is
         * the wire `totalPackages` and so must not include it.
         */
        private const val START_PACKAGES = 1

        /**
         * The device holds a file's start package about a second longer than its airtime before
         * the data follows — measured on the device, not derived from the airtime tables. The
         * estimate adds it once per transfer, so the countdown a host builds on it ends with the
         * transfer rather than a second before.
         */
        private const val START_PACKAGE_DEVICE_DELAY_MS = 1_000L

        fun calculateNumOfPackages(files: List<File>, spare: Int): Int {
            return files.sumOf { ceil(it.length().toDouble() / FILE_CHUNK_SIZE).toInt() } + spare
        }

        /**
         * V2 total wire-slot count (header + data + parity) for a given compressed payload size.
         * Used by the host to estimate transmission time before sending.
         */
        fun calculateTotalSlotsV2(compressedPayloadBytes: Long): Int {
            if (compressedPayloadBytes <= 0) return 0
            val dataChunks = ceil(compressedPayloadBytes.toDouble() / FILE_CHUNK_SIZE_V2).toInt()
            val parity = packageNumToAdd(dataChunks, SharedPreferencesUtil.getResilience().value)
            return 1 + dataChunks + parity  // header + data + parity
        }

        /** Whether [compressedPayloadBytes] fits on the wire under the current resilience setting. */
        fun fitsOnWireV2(compressedPayloadBytes: Long): Boolean {
            if (compressedPayloadBytes <= 0) return true
            val dataChunks = ceil(compressedPayloadBytes.toDouble() / FILE_CHUNK_SIZE_V2).toLong()
            if (dataChunks > MAX_TOTAL_PACKAGES) return false
            val n = dataChunks.toInt()
            return 1 + n + packageNumToAdd(n, SharedPreferencesUtil.getResilience().value) <= MAX_TOTAL_PACKAGES
        }

        /**
         * Airtime for one package on the radio this send would actually go out over.
         *
         * [carrier] is the one the caller picked, and is resolved the same way the send
         * itself resolves it. Passing null asks for the default carrier of
         * [functionalityType], which is only right when the caller has no carrier in hand —
         * an estimate made with null while the send routes over a different radio quotes
         * the wrong airtime.
         */
        @JvmStatic
        @JvmOverloads
        fun secondsPerPackage(functionalityType: FunctionalityType, carrier: Carrier? = null): Double {
            val ms = getRadioToSend(carrier, functionalityType)?.let(::packetAirtimeMs)
                ?: DEFAULT_SEND_INTERVAL_MS
            return ms / 1000.0
        }

        /**
         * Airtime of one file package on [radio], at the bandwidth the device last reported for
         * it. Both the send pacing and the estimate use this, so the two cannot drift apart.
         */
        internal fun packetAirtimeMs(radio: Carrier): Long =
            PacketAirtime.FILE.ms(radio.type, ConfigurationUtils.bandwidthFor(radio))

        /**
         * The estimate as a number, for callers that need to compute with it rather than show it.
         * Counts the start package on top of [numOfPackages], and the device's extra hold on it
         * ([START_PACKAGE_DEVICE_DELAY_MS]).
         */
        @JvmStatic
        @JvmOverloads
        fun estimateSendSeconds(
            numOfPackages: Int,
            functionalityType: FunctionalityType,
            carrier: Carrier? = null,
        ): Double = (numOfPackages.coerceAtLeast(0) + START_PACKAGES) *
            secondsPerPackage(functionalityType, carrier) +
            START_PACKAGE_DEVICE_DELAY_MS / 1000.0

        @JvmStatic
        @JvmOverloads
        fun calculateSendTime(
            numOfPackages: Int,
            functionalityType: FunctionalityType,
            carrier: Carrier? = null,
        ): String = formatSendTime(estimateSendSeconds(numOfPackages, functionalityType, carrier))

        /** `42 sec` · `12 min 30 sec` · `1 h 24 min 05 sec` */
        @JvmStatic
        fun formatSendTime(seconds: Double): String {
            val total = seconds.roundToInt().coerceAtLeast(0)
            return when {
                total < 60 -> String.format(Locale.US, "%d sec", total)
                total < 3600 -> String.format(Locale.US, "%d min %02d sec", total / 60, total % 60)
                else -> String.format(
                    Locale.US,
                    "%d h %02d min %02d sec",
                    total / 3600,
                    (total % 3600) / 60,
                    total % 60,
                )
            }
        }

        fun calculateAddedPackages (numOfPackages: Int) : Int{
            val factor = SharedPreferencesUtil.getResilience()
            return packageNumToAdd(numOfPackages, factor.value)
        }

        /**
         * The most packages one transfer can have, data and parity together. The wire numbers
         * them in two bytes — `StardustFileStartPackage.total` and `StardustFilePackage.current`
         * — and the `require`s there must agree with this value.
         */
        const val MAX_TOTAL_PACKAGES = 65_535

        /**
         * Whether a payload of [payloadBytes] can be sent at the current resilience setting —
         * its data packages plus the parity [calculateAddedPackages] would add. For a host to
         * check before offering Send; [sendFile] refuses anything over the limit regardless.
         */
        @JvmStatic
        fun fitsOnWire(payloadBytes: Long): Boolean =
            fitsOnWire(payloadBytes, SharedPreferencesUtil.getResilience().value)

        /**
         * The largest payload, in bytes, that [fitsOnWire] at the current resilience setting —
         * the figure to show the operator. Not a constant: higher resilience adds more parity,
         * so it shrinks the room left for data. About 3.56 MB at every setting today.
         */
        @JvmStatic
        fun maxPayloadBytes(): Long =
            maxPayloadBytes(SharedPreferencesUtil.getResilience().value)

        internal fun fitsOnWire(payloadBytes: Long, factor: Int): Boolean {
            if (payloadBytes <= 0) return true
            val dataPackages = ceil(payloadBytes.toDouble() / FILE_CHUNK_SIZE).toLong()
            // Checked before the Int conversion below: a multi-gigabyte payload's package
            // count does not fit in an Int.
            if (dataPackages > MAX_TOTAL_PACKAGES) return false
            val n = dataPackages.toInt()
            return n + packageNumToAdd(n, factor) <= MAX_TOTAL_PACKAGES
        }

        /**
         * Binary search over the data-package count. Valid because data plus parity only ever
         * grows with the data: parity is ceil(n * (10 + factor / sqrt(n)) / 100), and both of
         * its terms grow with n.
         */
        internal fun maxPayloadBytes(factor: Int): Long {
            var low = 1
            var high = MAX_TOTAL_PACKAGES
            while (low < high) {
                val mid = (low + high + 1) ushr 1
                if (mid + packageNumToAdd(mid, factor) <= MAX_TOTAL_PACKAGES) low = mid else high = mid - 1
            }
            return low.toLong() * FILE_CHUNK_SIZE
        }

        private fun packageNumToAdd(packageNum: Int, factor: Int): Int {
            require(factor in listOf(20, 60, 120)) { "Factor must be one of: 20, 60, or 120" }
            require(packageNum > 0) { "packageNum must be > 0" }

            // Step 1: raw percentage
            var percent = 10 + factor / sqrt(packageNum.toDouble())

            // Step 2: clamp between 5% and 100%
            percent = percent.coerceIn(5.0, 100.0)

            // Step 3: calculate packages to add
            var toAdd = ceil(packageNum * (percent / 100)).toInt()

            // Step 4: enforce minimum 2 packages
            toAdd = maxOf(2, toAdd)

            return toAdd
        }
    }
}

enum class Resilience (val value : Int) {
    Low (20),
    Medium (60),
    High (120),
}
