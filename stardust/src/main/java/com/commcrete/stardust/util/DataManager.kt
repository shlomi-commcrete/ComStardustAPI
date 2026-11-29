package com.commcrete.stardust.util

import android.content.Context
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanResult
import android.location.Location
import androidx.lifecycle.MutableLiveData
import com.commcrete.bittell.util.text_utils.createDataByteArray
import com.commcrete.bittell.util.text_utils.getAsciiValue
import com.commcrete.bittell.util.text_utils.getIsAck
import com.commcrete.bittell.util.text_utils.getIsPartType
import com.commcrete.bittell.util.text_utils.splitMessage
import com.commcrete.stardust.StardustAPI
import com.commcrete.stardust.StardustAPICallbacks
import com.commcrete.stardust.StardustAPIPackage
import com.commcrete.stardust.ai.codec.AIModuleInitializer
import com.commcrete.stardust.ble.BleManager
import com.commcrete.stardust.ble.BleScanner
import com.commcrete.stardust.ble.BlePermissions
import com.commcrete.stardust.ble.ClientConnection
import com.commcrete.stardust.ble.CompanionDeviceHelper
import com.commcrete.stardust.ble.PairingRepository
import androidx.lifecycle.asFlow
import com.commcrete.stardust.transport.PairingFailure
import com.commcrete.stardust.transport.PairingState
import com.commcrete.stardust.transport.PairingTracker
import com.commcrete.stardust.crypto.SecureKeyUtils
import com.commcrete.stardust.enums.FunctionalityType
import com.commcrete.stardust.location.LocationUtils
import com.commcrete.stardust.location.PollingUtils
import com.commcrete.stardust.room.RepositoryProvider
import com.commcrete.stardust.room.StardustStorage
import com.commcrete.stardust.room.new_db.AppRepository
import com.commcrete.stardust.room.new_db.message.FileTransferCancellation
import com.commcrete.stardust.room.new_db.message.MessageEntity
import com.commcrete.stardust.room.new_db.message.MessageExtraData
import com.commcrete.stardust.room.new_db.message.MessageState
import com.commcrete.stardust.room.new_db.message.MessageType
import com.commcrete.stardust.room.new_db.message.SendProgress
import com.commcrete.stardust.room.new_db.message.toDeliveryRd
import com.commcrete.stardust.stardust.StardustInitConnectionHandler
import com.commcrete.stardust.stardust.StardustInitConnectionHandler.requireLocalSrcDst
import com.commcrete.stardust.stardust.StardustPackageHandler
import com.commcrete.stardust.stardust.StardustPackageUtils
import com.commcrete.stardust.stardust.model.config.CarrierType
import com.commcrete.stardust.stardust.model.config.CurrentPreset
import com.commcrete.stardust.stardust.model.config.PresetSwitchRequest
import com.commcrete.stardust.stardust.model.config.PacketAirtime
import com.commcrete.stardust.stardust.model.StardustPackage
import com.commcrete.stardust.usb.BittelUsbManager2
import com.commcrete.stardust.util.FileSender.OnFileStatusChange
import com.commcrete.stardust.util.audio.CodecAvailability
import com.commcrete.stardust.util.audio.PlayerUtils
import com.commcrete.stardust.util.audio.PttInterface
import com.commcrete.stardust.audio.v2.adapter.VolumeUiAdapter
import com.commcrete.stardust.audio.v2.flag.PttPipelineFeatureFlag
import com.commcrete.stardust.audio.v2.framework.PttV2Wiring
import com.commcrete.stardust.util.audio.RecorderUtils
import com.commcrete.stardust.util.connectivity.PortUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("StaticFieldLeak")
object DataManager : StardustAPI, PttInterface {

    /** Body of the chat row written when the user asks a contact for its location. */
    const val LOCATION_REQUEST_TEXT = "Location Request"

    /** StardustLog, not Timber: the host app plants no Timber tree, so Timber output is lost. */
    private const val LOG_TAG = "DataManager"

    private var clientConnection : ClientConnection?  = null
    private var bittelusbManager : BittelUsbManager2?  = null
    private var bittelPackageHandler : StardustPackageHandler? = null
    private var pollingUtils : PollingUtils? = null

    lateinit var appContext : Context
    lateinit var pluginContext: Context
    lateinit var fileLocation : String

    private var bleScanner : BleScanner? = null
    private var source : String? = null
    private var chatId : String? = null
    private var destination : String? = null
    private var stardustAPICallbacks : StardustAPICallbacks? = null

    private var savePTTFiles: Boolean? = null

    var isPlayPttFromSdk = true

    private val fileSenders = ConcurrentHashMap<String, FileSender>() // <uuid, FileSender>

    /** Must be called once via [init] before any other DataManager function is used. */
    private fun initAppContext(appContext: Context) {
        val normalized = appContext.applicationContext
        if (!this::appContext.isInitialized) {
            this.appContext = normalized
        } else if (this.appContext !== normalized) {
            StardustLog.w(LogType.GENERAL, LOG_TAG, "DataManager already has a context. Keeping the original app context.")
        }
    }

    private fun initPluginContext(pluginContext: Context) {
        this.pluginContext = pluginContext
    }

    /** Call at the start of every public function to ensure [init] was called first. */
    private fun checkInitialized() {
        check(this::appContext.isInitialized) {
            "DataManager is not initialized. Call DataManager.init(appContext, pluginContext) first."
        }
    }

    override fun init(appContext: Context, pluginContext: Context, fileLocation: String) {
        initAppContext(appContext)
        initPluginContext(pluginContext)
        RegisteredUserUtils.updateRegisteredUser(SharedPreferencesUtil.getAppUser())

        SharedPreferencesUtil.getIsErased().let {
            if (it) throw IllegalStateException("Device is erased, please reset the device")
        }


        requireFileLocation(fileLocation)
        StardustLog.start(StardustStorage.logsDir)
        AIModuleInitializer.initModules()

        runCatching {
            val debugOutFile = File(DataManager.appContext.cacheDir, "decoded_data.txt")
            if (debugOutFile.exists()) debugOutFile.delete()
        }
    }


    internal fun getClientConnection() : ClientConnection {
        checkInitialized()
        BleManager.initBleConnectState()
        if(clientConnection == null) {
            clientConnection = ClientConnection()

            StardustLog.d(LogType.CONFIG, "ConfigDebug","RECYCLED!!!! getClientConnection")
        }
        getStardustPackageHandler()
        return clientConnection!!
    }

    internal fun getUsbManager() : BittelUsbManager2 {
        checkInitialized()
        if(bittelusbManager == null) {
            bittelusbManager = BittelUsbManager2
            bittelusbManager?.init()
        }
        return bittelusbManager!!
    }

    internal fun getStardustPackageHandler(): StardustPackageHandler {
        checkInitialized()
        if(bittelPackageHandler == null) {
            bittelPackageHandler = StardustPackageHandler(clientConnection)
        }
        return bittelPackageHandler!!
    }

    internal fun getPollingUtils(): PollingUtils{
        checkInitialized()
        if(pollingUtils == null){
            pollingUtils = PollingUtils()
        }
        return pollingUtils!!
    }

    override fun sendMessage(chatId: String, stardustAPIPackage: StardustAPIPackage, text: String) {
        checkInitialized()
        CoroutineScope(Dispatchers.IO).launch {
            val data = StardustPackageUtils.byteArrayToIntArray(createDataByteArray(
                getAsciiValue(text) ))
            val splitData = splitMessage(data)

            // No radio connected: nothing can go out, so nothing is queued — the queue is cleared
            // on disconnect and a package left in it would go out on the NEXT link, long after the
            // operator gave up. The attempt is still recorded, as FAILED DISCONNECTED, so it is
            // not lost silently. Checked before the RD lookup, which comes back empty without a
            // link and used to end this send with no row at all.
            if (!isLinkUp()) {
                StardustLog.w(LogType.TEXT, LOG_TAG, "text not sent: no radio connected")
                saveRefusedText(chatId, stardustAPIPackage, text)
                return@launch
            }

            // Linked, but no RD to carry a text (none configured for it, or the chosen one gone).
            // Recorded like the no-link case, as ERROR — it used to end the send with no row and
            // no log, the message simply vanishing.
            val radio = CarriersUtils.getRadioToSend(stardustAPIPackage.carrier, FunctionalityType.TEXT) ?: run {
                StardustLog.w(LogType.TEXT, LOG_TAG, "text not sent: no RD to send it on")
                saveRefusedText(chatId, stardustAPIPackage, text, FileReceiver.FileFailure.ERROR)
                return@launch
            }

            // A text in more than one package occupies the air for several intervals, so it is
            // saved SENDING, with how many of its parts have gone out recorded on the row as
            // they go — see SendProgress. One package is either away or not, as it always was:
            // saved SENT, with nothing to record.
            val isMultiPart = splitData.size > 1
            val unsent = MessageExtraData.Text(
                text = text,
                sendProgress = if (isMultiPart) SendProgress(partsSent = 0, partsNeeded = splitData.size) else null,
                locationRequested = stardustAPIPackage.requireAck,
                // Here, not on the saved row: each progress write rewrites the row from this.
                deliveryRd = radio.toDeliveryRd(),
            )

            // Saved before the packages go out, because each of them carries this row's id and
            // the ACK uses it to mark the row received. Wrapped so it cannot stop the send: an
            // exception here would kill this coroutine and no part of the message would leave.
            // Failing costs the row and the ack linkage, never the message.
            val id = try {
                getAppRepo().saveMessage(
                    message = MessageEntity(
                        chatId = chatId,
                        senderID = stardustAPIPackage.senderId,
                        receiverID = stardustAPIPackage.receiverId,
                        state = if (isMultiPart) MessageState.SENDING else MessageState.SENT,
                        extraData = unsent,
                    ),
                    groupId = stardustAPIPackage.groupId
                )
            } catch (e: CancellationException) {
                // Rethrown, never logged: cancellation is this coroutine being told to stop, not a
                // database error. Swallowing it would send the message after the caller gave up.
                throw e
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Message could not be saved; sending it anyway", e)
                null
            }

            // Registered so a lost link can stop it — see stopInFlightOutgoingTexts. Only a
            // multi-part send has parts left to stop.
            val sendJob = coroutineContext[Job]
            if (isMultiPart && sendJob != null) outgoingTextSends.add(sendJob)
            // Per send: a broken database fails every part's progress write, so it logs once.
            val logOnce = LogOnce()
            var partsSent = 0
            // Raised when the link is found gone between parts without a disconnect event having
            // stopped this send first — the event and this check race, and either may see it.
            var linkLost = false
            try {
                for ((index, split) in splitData.withIndex()) {
                    // A part is not handed to a dead link. The first part was covered by the
                    // check at the top; a single-package text has no later part to check.
                    if (isMultiPart && !isLinkUp()) {
                        linkLost = true
                        break
                    }
                    // 1-based: only the final part carries LAST and, when asked for, DEMAND_ACK.
                    val messageNum = index + 1
                    val mPackage = StardustPackageUtils.getStardustPackage(
                        source = stardustAPIPackage.senderId,
                        destination = stardustAPIPackage.receiverId,
                        stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_MESSAGE,
                        data = split)
                    mPackage.stardustControlByte.stardustAcknowledgeType = getIsAck(messageNum, splitData.size, isAck = stardustAPIPackage.requireAck)
                    mPackage.stardustControlByte.stardustPartType = getIsPartType(messageNum, splitData.size)
                    mPackage.isDemandAck = if(messageNum == splitData.size) stardustAPIPackage.requireAck else false
                    mPackage.messageNumber = splitData.size
                    mPackage.idNumber = id
                    mPackage.stardustControlByte.stardustDeliveryType = radio.deliveryType
                    // Registered before the send, so a fast TxEnd cannot arrive ahead of its
                    // ticket. The last part registers too: its TxEnd must be consumed here and not
                    // release another sender's package early.
                    val interval = TextPartPacing.sendIntervalMs(radio)
                    val transmitted = CompletableDeferred<Unit>()
                    val ticket = TxEndGate.register(radio, interval) { transmitted.complete(Unit) }
                    sendDataToBle(mPackage)
                    // The next part goes on TxEnd or when the interval runs out, whichever is
                    // first. The LAST part waits the same way, because its TxEnd is what says the
                    // message is out. Claiming on timeout makes a TxEnd that lands just after it a
                    // no-op. A single-package text does not wait: there is no next part and no
                    // row to settle.
                    if (isMultiPart) {
                        val txEnded = withTimeoutOrNull(interval) { transmitted.await() } != null
                        if (!txEnded) {
                            ticket.claimByTimeout()
                            // An interval only stands in for TxEnd while the link is up: one that
                            // ran out on a dead link says nothing about the part.
                            if (!isLinkUp()) {
                                linkLost = true
                                break
                            }
                        }
                        // Reaching this line is what makes the part count as sent: its TxEnd came,
                        // or its interval ran out with the link still up. A lost link cancels this
                        // coroutine (stopInFlightOutgoingTexts), which throws out of the wait above
                        // before the part can be counted — see SendProgress.
                        partsSent++
                        if (id != null) {
                            // NonCancellable: a part that went out must be on the row even if the
                            // link drops while this is being written, or the settlement below
                            // would count one part short.
                            withContext(NonCancellable) {
                                recordSendProgress(id, unsent.copy(sendProgress = SendProgress(partsSent, splitData.size)), logOnce)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                // The link was lost — stopInFlightOutgoingTexts is the only thing that cancels a
                // send. The row is settled by what had really gone out by then — SENT if every
                // part had, FAILED DISCONNECTED if not — rather than left SENDING. NonCancellable
                // because this coroutine is already cancelled and a plain suspend call would throw
                // before writing.
                if (isMultiPart && id != null) {
                    withContext(NonCancellable) { settleInterruptedText(id, FileReceiver.FileFailure.DISCONNECTED) }
                }
                throw e
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Multi-part text send stopped before its last part", e)
                if (isMultiPart && id != null) settleInterruptedText(id, FileReceiver.FileFailure.ERROR)
                return@launch
            } finally {
                sendJob?.let { outgoingTextSends.remove(it) }
                val repeats = logOnce.reset()
                if (repeats.isNotEmpty()) StardustLog.w(LogType.TEXT, LOG_TAG, "text part lines not repeated: $repeats")
            }
            if (linkLost) {
                StardustLog.w(LogType.TEXT, LOG_TAG, "link gone mid-send — stopping outgoing text")
                if (id != null) settleInterruptedText(id, FileReceiver.FileFailure.DISCONNECTED)
                return@launch
            }
            StardustLog.i(LogType.TEXT, LOG_TAG, "text sent: ${splitData.size} part(s)")
            // Ran to its own end: every part was counted above, so this is SENT without
            // re-reading the row — a progress write that failed must not turn a delivered
            // message into a failure.
            if (isMultiPart && id != null) {
                try {
                    getAppRepo().settleOutgoing(id, MessageState.SENT)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Left SENDING with every part recorded but the last write lost; the startup
                    // sweep settles it by its progress. Logged because until then it reads as
                    // still sending.
                    StardustLog.e(LOG_TAG, "Outgoing text could not be settled as SENT", e)
                }
            }
        }
    }

    /**
     * Multi-part text sends still going out, so a lost link can stop them. A [Job] rather than
     * a flag because stopping is cancellation: it throws out of the part's TxEnd wait, which is
     * what keeps a part cut short by the disconnect from being counted as sent.
     */
    private val outgoingTextSends: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /**
     * Stops every multi-part text still going out when the radio went away. Without this the
     * send loop walked on through its timers into a dead link and then reported the text SENT.
     * Each one settles its own row by the progress it recorded — see `sendMessage`.
     */
    internal fun stopInFlightOutgoingTexts() {
        if (outgoingTextSends.isEmpty()) return
        StardustLog.w(LogType.TEXT, LOG_TAG, "link lost — stopping ${outgoingTextSends.size} outgoing text(s) in flight")
        outgoingTextSends.forEach { it.cancel() }
    }

    /**
     * Writes how many parts of an outgoing text have gone out. Never throws: a lost progress
     * write only means an early settlement counts fewer parts, which errs towards FAILED.
     */
    private suspend fun recordSendProgress(messageId: Long, extraData: MessageExtraData, logOnce: LogOnce) {
        try {
            getAppRepo().updateSendProgress(messageId, extraData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (logOnce.first("progress-write-failed")) StardustLog.e(LOG_TAG, "Outgoing text progress could not be recorded", e)
        }
    }

    /**
     * Whether a radio link is up to carry a package — BLE or USB. The transport flags, not the
     * handshake state: a package queued during the handshake is the handshake's own, and this
     * gates only the operator's messages.
     */
    internal fun isLinkUp(): Boolean = BleManager.isBluetoothConnected() || BleManager.isUSBConnected

    /**
     * Records a text that was not sent: a FAILED row with [failure] —
     * [FileReceiver.FileFailure.DISCONNECTED] when no radio was connected, ERROR when one was but
     * offered no RD to send it on — so the attempt shows in the conversation with its reason and
     * can be sent again. Never throws; a row that cannot be written is logged.
     */
    private suspend fun saveRefusedText(
        chatId: String,
        stardustAPIPackage: StardustAPIPackage,
        text: String,
        failure: FileReceiver.FileFailure = FileReceiver.FileFailure.DISCONNECTED,
    ) {
        try {
            getAppRepo().saveMessage(
                message = MessageEntity(
                    chatId = chatId,
                    senderID = stardustAPIPackage.senderId,
                    receiverID = stardustAPIPackage.receiverId,
                    state = MessageState.FAILED,
                    // What was asked for, though nothing left: the row is the attempt.
                    extraData = MessageExtraData.Text(
                        text = text,
                        failure = failure,
                        locationRequested = stardustAPIPackage.requireAck,
                    ),
                ),
                groupId = stardustAPIPackage.groupId,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            StardustLog.e(LOG_TAG, "Refused text could not be recorded", e)
        }
    }

    /**
     * Settles an outgoing text that stopped before its own end by the progress on its row, as
     * FAILED for [failure] when not every part had gone out. Never throws: a row that cannot be
     * written is settled the same way by the startup sweep.
     */
    private suspend fun settleInterruptedText(messageId: Long, failure: FileReceiver.FileFailure) {
        try {
            val settled = getAppRepo().settleInterruptedSend(messageId, failure)
            StardustLog.i(LogType.TEXT, LOG_TAG, "interrupted outgoing text settled as ${settled ?: "unchanged (already settled)"}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            StardustLog.e(LOG_TAG, "Interrupted outgoing text could not be settled", e)
        }
    }


    @SuppressLint("MissingPermission")
    override fun startPTT(chatId: String, stardustAPIPackage: StardustAPIPackage, codeType: RecorderUtils.CODE_TYPE): File? {
        checkInitialized()
        this.source = stardustAPIPackage.senderId
        this.destination = stardustAPIPackage.receiverId
        this.chatId = chatId
        RecorderUtils.init(this)
        return RecorderUtils.startRecording(chatId, stardustAPIPackage.receiverId, stardustAPIPackage.carrier, codeType)
    }

    override fun setPttTarget(chatId: String, destination: String) {
        this.chatId = chatId
        this.destination = destination
    }

    @SuppressLint("MissingPermission")
    override fun stopPTT(chatId: String, stardustAPIPackage: StardustAPIPackage, codeType: RecorderUtils.CODE_TYPE, file: File?) {
        checkInitialized()
        RecorderUtils.stopRecording(chatId = chatId, receiverId = stardustAPIPackage.receiverId, carrier = stardustAPIPackage.carrier, codeType = codeType, file = file)
    }

    override fun setPttVolume(streamId: String, level: Float) {
        pttVolumeAdapter()?.setVolume(streamId, level)
    }

    override fun setPttMuted(streamId: String, muted: Boolean) {
        pttVolumeAdapter()?.setMuted(streamId, muted)
    }

    /**
     * Per-stream volume exists only on the v2 PTT pipeline (the legacy path plays every incoming PTT
     * through one process-wide AudioTrack), so this returns null — and the API call becomes a no-op —
     * when the flag is off. [PttV2Wiring.init] is idempotent and needed here because the host may set a
     * level before any PTT has been sent or received, which is what otherwise wires the pipeline up.
     */
    private fun pttVolumeAdapter(): VolumeUiAdapter? {
        checkInitialized()
        if (!PttPipelineFeatureFlag.isEnabled(appContext)) return null
        PttV2Wiring.init(appContext)
        return PttV2Wiring.volumeAdapter
    }

    override fun sendLocation(chatId: String, stardustAPIPackage: StardustAPIPackage, location: Location) {
        checkInitialized()
        val stardustPackage = StardustPackageUtils.getStardustPackage(
            source = stardustAPIPackage.senderId,
            destination = stardustAPIPackage.receiverId,
            stardustOpCode = StardustPackageUtils.StardustOpCode.RECEIVE_LOCATION)

        val radio = CarriersUtils.getRadioToSend(stardustAPIPackage.carrier, functionalityType = FunctionalityType.LOCATION) ?: return
        LocationUtils.sendLocation(chatId,stardustPackage, location, getClientConnection(), isHR = radio.deliveryType, sentOn = radio)
    }

    override fun sendImage(data: FileUtils.FileTransferData.Send, onFileStatusChange: OnFileStatusChange): Deferred<Boolean> {
        return onSendFile(data, onFileStatusChange)
    }

    override fun sendFile(data: FileUtils.FileTransferData.Send, onFileStatusChange: OnFileStatusChange): Deferred<Boolean> {
        return onSendFile(data, onFileStatusChange)
    }

    private fun onSendFile(data: FileUtils.FileTransferData.Send, onFileStatusChange: OnFileStatusChange): Deferred<Boolean> {
        checkInitialized()
        val sender = FileSender(data)
        fileSenders.put(data.id, sender)
        return sender.sendFile(object : OnFileStatusChange {
            override fun finishSending(data: FileUtils.FileTransferData.Send) {
                super.finishSending(data)
                onFileStatusChange.finishSending(data)
                fileSendObserver()?.finishSending(data)
                fileSenders.remove(data.id)
            }

            override fun startSending(data: FileUtils.FileTransferData.Send) {
                super.startSending(data)
                onFileStatusChange.startSending(data)
                fileSendObserver()?.startSending(data)
            }

            override fun stopSending(data: FileUtils.FileTransferData.Send) {
                super.stopSending(data)
                onFileStatusChange.stopSending(data)
                fileSendObserver()?.stopSending(data)
                fileSenders.remove(data.id)
            }

            override fun updateStep(data: FileUtils.FileTransferData.Send, percentage: Int) {
                super.updateStep(data, percentage)
                onFileStatusChange.updateStep(data, percentage)
                fileSendObserver()?.updateStep(data, percentage)
            }

            override fun failedSending(
                data: FileUtils.FileTransferData.Send,
                failure: FileReceiver.FileFailure,
            ) {
                super.failedSending(data, failure)
                onFileStatusChange.failedSending(data, failure)
                fileSendObserver()?.failedSending(data, failure)
                fileSenders.remove(data.id)
            }

            override fun cancelledSending(
                data: FileUtils.FileTransferData.Send,
                cancellation: FileTransferCancellation,
            ) {
                super.cancelledSending(data, cancellation)
                onFileStatusChange.cancelledSending(data, cancellation)
                fileSendObserver()?.cancelledSending(data, cancellation)
                fileSenders.remove(data.id)
            }
        })
    }

    /** See [StardustAPICallbacks.fileSendObserver]; read per event, as the callbacks can be replaced. */
    private fun fileSendObserver(): OnFileStatusChange? = stardustAPICallbacks?.fileSendObserver

    /**
     * Settles every file/image transfer that was still in flight when the radio went
     * away, in both directions: nothing further will ever be sent, received or reported
     * for them, so each is settled now rather than left hanging — by what had really
     * got through. A send whose needed packages had all gone out, or a receive holding
     * enough packages to rebuild the file, completes; the rest are recorded as
     * [FileReceiver.FileFailure.DISCONNECTED].
     */
    internal fun failInFlightFileTransfers() {
        failInFlightFileSends()
        bittelPackageHandler?.failInFlightFileReceivers()
    }

    /**
     * Ends every multi-part text still being received when the radio went away, as RECEIVED
     * with the parts that arrived and the reason it is incomplete — no further part, LAST
     * included, can join it on a new
     * session. Also drops the TxEnd tickets of the lost session.
     */
    internal fun settleInFlightIncomingTexts() {
        bittelPackageHandler?.settleInFlightTexts()
        // No TxEnd will answer anything still queued; senders fall back to their timers.
        TxEndGate.clear()
    }

    private fun failInFlightFileSends() {
        if (fileSenders.isEmpty()) return
        StardustLog.w(LogType.FILES, LOG_TAG, "device disconnected — failing ${fileSenders.size} outgoing file transfer(s) in flight")
        // Copy first: failOnDisconnect() notifies the host, whose callback removes the
        // sender from this very map.
        fileSenders.values.toList().forEach { it.failOnDisconnect() }
        fileSenders.clear()
    }

    override fun stopSendFile(data: FileUtils.FileTransferData.Send) {
        checkInitialized()
        fileSenders[data.id]?.stopSendingPackages()
    }

    override fun requestLocation(stardustAPIPackage: StardustAPIPackage) {
        checkInitialized()
        val radio = CarriersUtils.getRadioToSend(stardustAPIPackage.carrier, functionalityType = FunctionalityType.LOCATION) ?: run {
            StardustLog.w(LogType.LOCATION, LOG_TAG, "location request not sent: no RD to send it on")
            return
        }
        val stardustPackage = StardustPackageUtils.getStardustPackage(
            source = stardustAPIPackage.senderId,
            destination = stardustAPIPackage.receiverId,
            stardustOpCode = StardustPackageUtils.StardustOpCode.REQUEST_LOCATION)
        stardustPackage.stardustControlByte.stardustDeliveryType = radio.deliveryType
        Scopes.getDefaultCoroutine().launch {
            // Recorded as a plain outgoing text so the request shows up in the chat the
            // same way the location that answers it does. Wrapped because it runs first: an
            // exception here would kill this coroutine and the request would never be sent.
            try {
                getAppRepo().saveMessage(
                    // The resolved RD, not the requested one (null for AUTO): the row records what it went on.
                    pkg = stardustAPIPackage.copy(carrier = radio),
                    extraData = MessageExtraData.Text(text = LOCATION_REQUEST_TEXT),
                    state = MessageState.SENT,
                    type = MessageType.LOCATION_REQUEST,
                )
            } catch (e: CancellationException) {
                // Rethrown, never logged: cancellation is this coroutine being told to stop, not a
                // database error. Swallowing it would send the request after the caller gave up.
                throw e
            } catch (e: Exception) {
                StardustLog.e(LOG_TAG, "Location request could not be saved; sending it anyway", e)
            }
            sendDataToBle(stardustPackage)
            StardustLog.i(LogType.LOCATION, LOG_TAG, "location request sent")
        }
    }

    override fun sendSOS(stardustAPIPackage: StardustAPIPackage, location: Location, type: SOSUtils.SOS_REPORT_TYPES?) {
        checkInitialized()
        CoroutineScope(Dispatchers.IO).launch {
            SOSUtils.sendAlert(location = location, sosType = type, stardustAPIPackage = stardustAPIPackage)
        }
    }

    override fun sendRealSOS(location: Location): Boolean {
        checkInitialized()
        return OwnSosSender.send(location)
    }

    override fun ownSosState(): StateFlow<OwnSosSender.State> = OwnSosSender.state

    override fun cancelOwnSos(): Boolean = OwnSosSender.cancel()

    override fun retryOwnSos(): Boolean = OwnSosSender.retry()

    override fun AckSOS(stardustAPIPackage: StardustAPIPackage) {
        checkInitialized()
        Scopes.getDefaultCoroutine().launch {
            SOSUtils.ackSOS(stardustAPIPackage = stardustAPIPackage)
        }
    }

    override fun setSecurityKey(key: String, name: String) {
        checkInitialized()
        SecureKeyUtils.setSecuredKey(key, name)
    }

    override fun setSecurityKeyDefault() {
        checkInitialized()
        SecureKeyUtils.setSecuredKeyDefault()
    }

    override fun getSecurityKey(): ByteArray {
        checkInitialized()
        return SecureKeyUtils.getSecuredKey()
    }

    /**
     * The user asking to connect, so it lifts any suppression left by an earlier intentional
     * disconnect. Every explicit connect entry point does this — see
     * [com.commcrete.stardust.transport.ConnectionManager.allowAutoConnect].
     */
    override fun reconnectToCurrentDevice() {
        // No result type to carry a refusal; the host that withdrew the permit already knows why.
        if (!com.commcrete.stardust.transport.ConnectionManager.isConnectionPermitted()) {
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "reconnectToCurrentDevice refused: connections withdrawn by the host")
            return
        }
        com.commcrete.stardust.transport.ConnectionManager.allowAutoConnect()
        checkInitialized()
        getClientConnection().reconnectToDeviceFast()
    }

    override fun canRecord(): MutableLiveData<Boolean> {
        return RecorderUtils.canRecord
    }

    override fun switchToPreset(preset: CurrentPreset): PresetSwitchRequest {
        val (src, dst) = requireLocalSrcDst() ?: return PresetSwitchRequest.NoLocalIdentity

        val msg = StardustPackageUtils.getStardustPackage(
            data = arrayListOf<Int>().apply {
                add(preset.value)
            }.toIntArray().toTypedArray(),
            source = src,
            destination = dst,
            stardustOpCode = StardustPackageUtils.StardustOpCode.SWITCH_PRESET_REQUEST)
        getClientConnection().addMessageToQueue(msg)
        return PresetSwitchRequest.Queued
    }

    override fun scanForDevices(): kotlinx.coroutines.flow.StateFlow<com.commcrete.stardust.transport.ScanState> {
        checkInitialized()
        return com.commcrete.stardust.transport.DeviceDiscovery.start()
    }

    override fun stopScan() {
        checkInitialized()
        com.commcrete.stardust.transport.DeviceDiscovery.stop()
    }

    @Deprecated(
        "Collect scanForDevices() instead: it reports failures and already-bonded radios on the " +
            "same stream, and does not expose the framework ScanResult type.",
        ReplaceWith("scanForDevices()")
    )
    override fun scanForDevice() : MutableLiveData<List<ScanResult>> {
        checkInitialized()
        // Deprecated path only: the reason also reaches the host through ScanState.Failed, which is
        // where migrated code reads it from.
        @Suppress("DEPRECATION")
        val reason = when {
            !getClientConnection().isBluetoothEnabled() -> com.commcrete.stardust.BleUnavailableReason.BLUETOOTH_DISABLED
            !BlePermissions.hasScanPermission(appContext) -> com.commcrete.stardust.BleUnavailableReason.SCAN_PERMISSION_MISSING
            else -> null
        }
        @Suppress("DEPRECATION")
        reason?.let { getCallbacks()?.onConnectionUnavailable(it, null) }
        com.commcrete.stardust.transport.DeviceDiscovery.start()
        return getBleScanner().getScanResultsLiveData()
    }

    fun getStartupBleData() : BluetoothDevice? {
        checkInitialized()
        val savedAddress = SharedPreferencesUtil.getBittelDevice()
        if(savedAddress.isNullOrEmpty()) {
            val device =  getPairedDevices()
            device?.let {
                return it
            }
        } else {
            val device = getClientConnection().getBleConnectedStardustDeviceBySavedAddress(savedAddress)
            device?.let {
                return it
            }
        }
        return null
    }

     fun getPairedDevices() : BluetoothDevice?{
        checkInitialized()
        return getClientConnection().getBleConnectedStardustDevice()
    }

    fun getConnectedDevices() : BluetoothDevice? {
        checkInitialized()
        val connection = getClientConnection()
        return connection.mDevice ?: connection.getBlePairedStardustDevice()
    }

    fun bondOnStartup() {
        val user = RegisteredUserUtils.currentUserFlow.value
        StardustLog.d(LogType.CONFIG, "ConfigDebug",
            "bondOnStartup ENTER hasUser=${user != null} " +
                "isBluetoothEnabled=${getClientConnection().isBluetoothEnabled()}"
        )
        // Before anything that publishes state or offers adoptable radios: the host gate is closed.
        if (!com.commcrete.stardust.transport.ConnectionManager.isConnectionPermitted()) {
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "bondOnStartup skipped: connections withdrawn by the host")
            return
        }
        // Only attempt to (re)connect once a user is logged in.
        if (!RegisteredUserUtils.isUserLoggedIn()) {
            StardustLog.w(LogType.CONNECTION, LOG_TAG, "bondOnStartup skipped: no user logged in")
            StardustLog.w(LogType.CONFIG, "ConfigDebug", "bondOnStartup SKIPPED — no user logged in")
            return
        }
        // Do NOT connect after an intentional disconnect/unpair. The host calls this on start AND
        // on resume/other lifecycle events — observed three times in four minutes — so treating it
        // as "the user asked to connect" (which it previously did, by lifting the suppression) meant
        // every such call quietly undid a disconnect and re-published SEARCHING.
        //
        // No suppression can survive a process restart (the flag lives in a Kotlin object), so a
        // genuine cold start is never blocked by this. To connect after a disconnect the host calls
        // connect(address) or reconnectToCurrentDevice(), both of which lift the suppression.
        if (com.commcrete.stardust.transport.ConnectionManager.isAutoConnectSuppressed()) {
            // i, with the sibling "no user" line's tag and type: it answers "why no reconnect".
            StardustLog.i(LogType.CONNECTION, LOG_TAG,
                "bondOnStartup skipped: user disconnected/unpaired; waiting for an explicit connect")
            return
        }
        getClientConnection().initBleStatus()
        // Check if Bluetooth is enabled; if not, user will see a dialog
        if (!getClientConnection().isBluetoothEnabled()) {
            @Suppress("DEPRECATION")
            getCallbacks()?.onConnectionUnavailable(com.commcrete.stardust.BleUnavailableReason.BLUETOOTH_DISABLED, null)
            // BLUETOOTH_OFF derives to ConnectionState.Blocked(BLUETOOTH_OFF), so the unified stream
            // carries the same news.
            StardustInitConnectionHandler.updateConnectionState(StardustInitConnectionHandler.State.BLUETOOTH_OFF)
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "bondOnStartup: Bluetooth off")
            return
        }

        // Reconcile app pairing with the OS bond registry first, so a stale saved address
        // (OS bond removed externally) is cleared and a still-bonded device is honored.
        PairingRepository.reconcile()

        val pairedAddress = PairingRepository.currentPairedAddress()
        StardustLog.d(LogType.CONFIG, "ConfigDebug", "bondOnStartup paired=${pairedAddress != null}")
        if (pairedAddress != null) {
            val device = getClientConnection().getBleConnectedStardustDeviceBySavedAddress(pairedAddress)
            StardustLog.d(LogType.CONFIG, "ConfigDebug", "bondOnStartup resolvedDevice=${device != null}")
            if (device != null) {
                // Case 2 (saved-in-app device): unconditionally reset every piece of per-session
                // state that could silently block init on a reconnect — the InitConnectionHandler
                // singleton (state / attempts / timeoutJob / lastAddresses), and the
                // ClientConnection per-instance CAS gates (servicesDiscoveredHandled,
                // initStartTriggered, mtuRequested, hasCallback). Only THEN move to SEARCHING and
                // fire the connect. Skipping this reset was the reconnect regression vs master.
                StardustInitConnectionHandler.resetForNewSession()
                getClientConnection().resetForNewSession()
                StardustInitConnectionHandler.updateConnectionState(StardustInitConnectionHandler.State.SEARCHING)
                getClientConnection().bondToBleDeviceStartup(device)
                StardustLog.i(LogType.CONNECTION, LOG_TAG, "bondOnStartup: connecting to the paired radio")
                return
            }
        }

        // Not paired to a saved device. If Stardust devices are already bonded to the phone
        // (paired from Settings or another app), surface them so the user can choose to adopt
        // one instead of silently grabbing the first name match.
        val adoptable = PairingRepository.getAdoptableDevices()
        if (adoptable.isNotEmpty()) {
            // Hand off to the host. State is left for adoptDevice() to advance (to SEARCHING);
            // if the host ignores the callback the state simply stays DISCONNECTED (the default).
            @Suppress("DEPRECATION")
            getCallbacks()?.onAdoptableDevicesFound(adoptable)
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "bondOnStartup: no paired radio; ${adoptable.size} bonded radio(s) offered to the host")
        } else {
            StardustInitConnectionHandler.updateConnectionState(StardustInitConnectionHandler.State.DISCONNECTED)
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "bondOnStartup: no paired radio")
        }
    }

    @Deprecated(
        "scanForDevices() already lists these, flagged with DiscoveredDevice.alreadyBonded.",
        ReplaceWith("scanForDevices()")
    )
    override fun getAdoptableDevices(): List<com.commcrete.stardust.AdoptableDevice> {
        checkInitialized()
        return PairingRepository.getAdoptableDevices()
    }

    @Deprecated(
        "Use connect(address), which bonds or adopts as appropriate.",
        ReplaceWith("connect(address)")
    )
    override fun adoptDevice(address: String): Boolean {
        checkInitialized()
        return PairingRepository.adopt(address)
    }

    /**
     * The unified connection state (single source of truth): link + init-handshake status combined.
     */
    override fun connectionState(): kotlinx.coroutines.flow.StateFlow<com.commcrete.stardust.transport.ConnectionState> =
        com.commcrete.stardust.transport.ConnectionManager.connectionState

    @Deprecated("Renamed.", ReplaceWith("connectionState()"))
    fun getConnectionState(): kotlinx.coroutines.flow.StateFlow<com.commcrete.stardust.transport.ConnectionState> =
        connectionState()

    // ── Flow facade (Stage 5) ────────────────────────────────────────────────
    // Flow equivalents of the connection callbacks, backed by the existing LiveData. Additive:
    // the StardustAPICallbacks surface is unchanged. Messaging/PTT callbacks are intentionally
    // left as-is — this refactor is scoped to the connection layer.

    /** Emits true while a device is paired. Flow equivalent of the paired signal. */
    fun pairedFlow(): kotlinx.coroutines.flow.Flow<Boolean> = BleManager.isPaired.asFlow()

    /** Emits RSSI updates. Flow equivalent of [StardustAPICallbacks.onDeviceConnectionRSSIChanged]. */
    fun rssiFlow(): kotlinx.coroutines.flow.Flow<Int> = BleManager.rssi.asFlow()

    // ── CompanionDeviceManager (Stage 5) ─────────────────────────────────────
    // Thin pass-throughs to CompanionDeviceHelper for host discoverability. Association requires a
    // host Activity to launch the returned IntentSender and forward its result back.

    fun isCompanionDeviceSupported(): Boolean = CompanionDeviceHelper.isSupported()

    fun associateCompanionDevice(
        activity: android.app.Activity,
        onLaunch: (android.content.IntentSender) -> Unit,
        onError: (CharSequence) -> Unit,
    ) = CompanionDeviceHelper.associate(activity, onLaunch, onError)

    fun handleCompanionAssociationResult(data: android.content.Intent?): Boolean =
        CompanionDeviceHelper.handleAssociationResult(data)

    fun getCompanionAssociations(): List<String> = CompanionDeviceHelper.getAssociatedAddresses()

    /**
     * One entry point for both kinds of radio the pairing screen can show: an advertised one that
     * still needs bonding, and an already-bonded one that is simply adopted. Which path applies is
     * the SDK's problem, not the host's — [PairingRepository.adopt] returns false for an address
     * that isn't bonded, and that's the branch.
     */
    @SuppressLint("MissingPermission")
    override fun connect(address: String): StateFlow<PairingState> {
        checkInitialized()
        PairingTracker.begin(address)
        // Every connect path is gated on login anyway; refuse here so adopt doesn't persist a
        // device and so the host gets a reason instead of an endless Connecting.
        if (!RegisteredUserUtils.isUserLoggedIn()) {
            StardustLog.w(LogType.CONNECTION, LOG_TAG, "connect refused: no user logged in")
            PairingTracker.failed(address, PairingFailure.NotLoggedIn)
            return PairingTracker.state
        }
        if (!com.commcrete.stardust.transport.ConnectionManager.isConnectionPermitted()) {
            StardustLog.w(LogType.CONNECTION, LOG_TAG, "connect refused: connections withdrawn by the host")
            PairingTracker.failed(address, PairingFailure.NotPermitted)
            return PairingTracker.state
        }
        com.commcrete.stardust.transport.ConnectionManager.allowAutoConnect()
        // Scanning while connecting only competes with the GATT connect for the radio.
        com.commcrete.stardust.transport.DeviceDiscovery.stop()
        this.bleScanner = null

        if (PairingRepository.adopt(address)) {
            // Already bonded: no system dialog will come. Stay Connecting until the link is actually
            // up — the radio may be off, and adopt's patient connect would otherwise leave the host
            // on Paired + Searching forever. Bounded at 20s, then Failed(NotReachable).
            getClientConnection().startConnectDeadline(address)
            StardustLog.i(LogType.CONNECTION, LOG_TAG, "connect: adopting an already-bonded radio")
            return PairingTracker.state
        }

        val result = com.commcrete.stardust.transport.DeviceDiscovery.scanResultFor(address)
        val device = result?.device
            ?: runCatching { android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address) }.getOrNull()
            ?: run {
                StardustLog.w(LogType.CONNECTION, LOG_TAG, "connect failed: no such device")
                PairingTracker.failed(address, PairingFailure.NotReachable)
                return PairingTracker.state
            }
        // Same per-session reset the adopt path does: a user-driven pair is a new session, and a
        // stale SUCCESS/CANCELED left in the singleton otherwise blocks the init handshake when
        // services are discovered.
        StardustInitConnectionHandler.resetForNewSession()
        getClientConnection().resetForNewSession()
        StardustInitConnectionHandler.updateConnectionState(StardustInitConnectionHandler.State.SEARCHING)
        getClientConnection().bondToBleDevice(device, result?.scanRecord?.deviceName)
        StardustLog.i(LogType.CONNECTION, LOG_TAG, "connect: bonding a new radio")
        return PairingTracker.state
    }

    override fun pairingState(): StateFlow<PairingState> = PairingTracker.state

    override fun cancelPairing(): Boolean {
        checkInitialized()
        return getClientConnection().cancelPairing()
    }

    override fun pairedDevice(): StateFlow<com.commcrete.stardust.transport.PairedDevice?> {
        checkInitialized()
        return com.commcrete.stardust.transport.PairedDeviceTracker.state
    }

    @Deprecated(
        "Use connect(address), which also covers already-bonded radios.",
        ReplaceWith("connect(device.device.address)")
    )
    override fun connectToDevice(device: ScanResult) {
        connect(device.device.address)
    }

    override fun disconnectFromDevice(disconnectByForce: Boolean) {
        checkInitialized()
        // Intentional disconnect: stop the auto-reconnect watchdog so we don't fight the tear-down.
        com.commcrete.stardust.transport.ConnectionManager.disableAutoReconnect()
        // cleanupOnDisconnect() disposes file receivers and active transfers for ALL transports by
        // design, so it must not run while USB is still carrying the session — otherwise unpairing
        // BLE with USB connected kills in-flight USB file transfers too. This entry point is
        // BLE-scoped (it only ever tears down the BLE link below).
        if (BleManager.isUSBConnected) {
            StardustLog.d(LogType.CONFIG, "ConfigDebug", "disconnectFromDevice: USB active — skipping package-handler cleanup (BLE-scoped disconnect)")
        } else {
            cleanupPackageHandlerOnDisconnect()
        }
        getClientConnection().disconnectFromBLEDevice(disconnectByForce)
    }

    override fun logout() {
        checkInitialized()
        Scopes.getDefaultCoroutine().launch {
            RegisteredUserUtils.logout()
        }
    }

    override fun setCallback(stardustAPICallbacks: StardustAPICallbacks) {
        this.stardustAPICallbacks = stardustAPICallbacks
    }

    override fun getCarriers(): List<Carrier>? {
        checkInitialized()
        return CarriersUtils.sendableCarriers()
    }

    override fun observeCarriers(): Flow<List<Carrier>> {
        checkInitialized()
        return CarriersUtils.sendableCarriersFlow()
    }

    override fun isCodecAvailable(codeType: RecorderUtils.CODE_TYPE): Boolean =
        CodecAvailability.isAvailable(codeType)

    override fun getChannelTimeoutMs(carrier: Carrier, functionality: FunctionalityType): Long =
        PacketAirtime.timeoutFor(functionality).ms(carrier.type, ConfigurationUtils.bandwidthForF(carrier.index))

    override fun getChatId(): String {
        return this.chatId ?: ""
    }

    override fun getSource(): String {
        return this.source ?: ""
    }

    override fun getDestination(): String {
        return this.destination ?: ""
    }

    fun getUserUtils() : RegisteredUserUtils {
        checkInitialized()
        return RegisteredUserUtils
    }

    override fun sendDataToBle(pkg: StardustPackage) {
        getClientConnection().addMessageToQueue(pkg)
    }

    /**
     * Resolves where PTT recordings and received files are written.
     *
     * The host's [location] is treated as a *parent*: the SDK writes into a
     * `stardust/` subdirectory of it, never into it directly. That keeps the
     * tree unique to this plugin inside a data directory shared by every ATAK
     * plugin, and lets [StardustStorage.deleteAll] remove it together with the
     * database on a wipe. See [StardustStorage].
     */
    fun requireFileLocation (location : String) {
        this.fileLocation = StardustStorage.initMediaRoot(location)
    }

    fun getBleScanner(): BleScanner {
        checkInitialized()
        if(this.bleScanner == null) {
            bleScanner = BleScanner()
        }
        return bleScanner!!
    }

    fun getBleManager(): BleManager {
        checkInitialized()
        return BleManager
    }

    fun unpairDeviceBLE() {
        checkInitialized()
        disconnectFromDevice(disconnectByForce = true)
        getClientConnection().removeBittelBond()
    }

    /**
     * Settles everything in flight on an intentional disconnect, then empties the send path.
     * The unexpected-drop path in BleManager does the same set of steps — keep the two in step.
     * Settled first, cleared second: the settlements decide from what had already gone out, and
     * clearing the queue is what guarantees nothing more does.
     */
    private fun cleanupPackageHandlerOnDisconnect() {
        failInFlightFileSends()
        stopInFlightOutgoingTexts()
        getClientConnection().clearPendingSends()
        // cleanupOnDisconnect() fails the in-flight receives before disposing them.
        bittelPackageHandler?.cleanupOnDisconnect()
        TxEndGate.clear()
    }

    fun getPortUtils(): PortUtils {
        checkInitialized()
        return PortUtils
    }

    fun getSharedPreferences(): SharedPreferencesUtil {
        checkInitialized()
        return SharedPreferencesUtil
    }

    fun getFolderReader(): FolderReader {
        checkInitialized()
        return FolderReader
    }

    fun getDataUtil(): ContactsFileParserUtil {
        checkInitialized()
        return ContactsFileParserUtil
    }

    fun getPlayerUtils(): PlayerUtils {
        checkInitialized()
        return PlayerUtils
    }

    fun getAppRepo(): AppRepository {
        return RepositoryProvider.appRepository()
    }


    fun getCallbacks() : StardustAPICallbacks? {
        return stardustAPICallbacks
    }

    fun getSavePTTFilesRequired(): Boolean {
        checkInitialized()
        if (savePTTFiles == null) {
            savePTTFiles = SharedPreferencesUtil.getSavePTTFiles()
        }
        return savePTTFiles != false
    }

    fun updateSavePTTFilesRequired(isRequired: Boolean) {
        checkInitialized()
        savePTTFiles = isRequired
        SharedPreferencesUtil.setSavePTTFiles(isRequired)
    }

    fun initRemoteConfig() {
        checkInitialized()
        RemoteConfigUtils.initLocalDefaults()
    }

    /**
     * The logout wipe: every chat, contact and message row, **and** the PTT
     * recordings and received files that belong to them.
     *
     * The files go with the rows deliberately. `clearData` drops every row that
     * referenced them, so leaving them behind would strand the previous user's
     * audio and attachments on disk — unreachable through the UI, still
     * readable on the device, and inherited by whoever logs in next.
     *
     * The database file itself and the extracted models survive; only the media
     * is removed. The security wipe that takes everything is
     * [StardustStorage.deleteAll], called from `EraseUtils`.
     */
    suspend fun cleanAllDatabases(): Boolean {
        checkInitialized()
        val databasesCleared = getAppRepo().clearData()
        val mediaCleared = withContext(Dispatchers.IO) { StardustStorage.clearMedia() }
        return databasesCleared && mediaCleared
    }

    /**
     * Deletes the media of chats that still exist, leaving the rows in place —
     * "free up space", not "wipe". Narrower than [cleanAllDatabases], which
     * drops the rows and all media together, and than
     * [StardustStorage.deleteAll], which takes the database too.
     *
     * Only reaches per-chat directories whose name matches a current chat id,
     * so media already orphaned by a deleted chat is not its job. Nothing in
     * the SDK calls this; it exists for the host.
     */
    suspend fun deleteChatFiles(): CleanResult = withContext(Dispatchers.IO) {

        withProcessFileLock("clean_user_files") {

            val dirs = FileUtils.getAllChatFilesDirs()
            val failed = mutableListOf<File>()

            dirs.forEachIndexed { index, dir ->
                try {
                    if (dir.exists() && !dir.deleteRecursively()) {
                        failed += dir
                    }
                } catch (e: Exception) {
                    StardustLog.e(LOG_TAG, "Failed deleting a chat files directory", e)
                    StardustLog.d(LogType.STORAGE, LOG_TAG, "Failed deleting ${dir.absolutePath}")
                    failed += dir
                }
            }


            CleanResult(
                success = failed.isEmpty(),
                failedDirs = failed
            )
        }
    }

    inline fun <T> withProcessFileLock(
        lockName: String,
        block: () -> T
    ): T {
        // Name-prefixed rather than moved into the SDK's own tree: this function
        // is public and inline, so it cannot reach the internal StardustStorage.
        // Lock names like "clean_user_files" are generic and the host's files
        // directory is shared with every plugin, so the prefix is what keeps
        // them apart. Locks are process coordination, not data — nothing needs
        // to wipe them.
        val lockFile = File(appContext.filesDir, "stardust_$lockName.lock")
        RandomAccessFile(lockFile, "rw").channel.use { channel ->
            channel.lock().use {
                return block()
            }
        }
    }

    data class CleanResult(
        val success: Boolean,
        val failedDirs: List<File>
    )
}