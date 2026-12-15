package com.commcrete.stardust.stardust

import android.os.Handler
import android.os.Looper
import com.commcrete.bittell.util.bittel_package.model.StardustFileParser
import com.commcrete.bittell.util.bittel_package.model.StardustFileStartParser
import com.commcrete.bittell.util.text_utils.getCharValue
import com.commcrete.stardust.StardustAPIPackage
import com.commcrete.stardust.ble.BleManager
import com.commcrete.stardust.ble.ClientConnection
import com.commcrete.stardust.enums.FunctionalityType
import com.commcrete.stardust.enums.LimitationType
import com.commcrete.stardust.location.LocationUtils
import com.commcrete.stardust.request_objects.RegisterUser
import com.commcrete.stardust.room.new_db.internal.normalizeIdOrNull
import com.commcrete.stardust.room.new_db.message.MessageExtraData
import com.commcrete.stardust.room.new_db.message.MessageState
import com.commcrete.stardust.room.new_db.message.MessageType
import com.commcrete.stardust.stardust.model.StardustAddressesPackage
import com.commcrete.stardust.stardust.model.StardustAddressesParser
import com.commcrete.stardust.stardust.model.StardustControlByte
import com.commcrete.stardust.stardust.model.StardustLocationParser
import com.commcrete.stardust.util.LogOnce
import com.commcrete.stardust.util.LogType
import com.commcrete.stardust.util.LogUtils
import com.commcrete.stardust.util.OwnSosSender
import com.commcrete.stardust.util.SharedPreferencesUtil
import com.commcrete.stardust.util.StardustLog
import com.commcrete.stardust.util.update.StardustUpdateProcess
import com.commcrete.stardust.stardust.model.StardustLogParser
import com.commcrete.stardust.stardust.model.StardustPackage
import com.commcrete.stardust.stardust.model.PacketIdBatches
import com.commcrete.stardust.util.CarriersUtils
import com.commcrete.stardust.util.TextPartPacing
import com.commcrete.stardust.security.EraseUtils
import com.commcrete.stardust.stardust.StardustInitConnectionHandler.listener
import com.commcrete.stardust.stardust.StardustInitConnectionHandler.requireLocalSrcDst
import com.commcrete.stardust.stardust.mapper.StardustPackageApiMapper
import com.commcrete.stardust.stardust.model.StardustAppEventPackage
import com.commcrete.stardust.stardust.model.StardustAppEventPackage.StardustAppEventType.*
import com.commcrete.stardust.stardust.model.StardustAppEventParser
import com.commcrete.stardust.stardust.model.StardustBatteryParser
import com.commcrete.stardust.stardust.model.StardustFileStartPackage
import com.commcrete.stardust.stardust.model.StardustGroupStatusParser
import com.commcrete.stardust.usb.BittelUsbManager2
import com.commcrete.stardust.util.AdminUtils
import com.commcrete.stardust.util.AppEvents
import com.commcrete.stardust.util.ConfigurationUtils
import com.commcrete.stardust.audio.v2.flag.PttPipelineFeatureFlag
import com.commcrete.stardust.audio.v2.framework.PttV2Wiring
import com.commcrete.stardust.util.DataManager
import com.commcrete.stardust.util.FileReceiver
import com.commcrete.stardust.util.FileReceiverV2
import com.commcrete.stardust.util.V2HeaderDropTestSwitch
import com.commcrete.stardust.stardust.model.StardustFileStartParserV2
import com.commcrete.stardust.stardust.model.V2DataPacket
import com.commcrete.stardust.stardust.model.V2HeaderData
import com.commcrete.stardust.util.GroupsUtils
import com.commcrete.stardust.util.RegisteredUserUtils
import com.commcrete.stardust.util.SOSUtils
import com.commcrete.stardust.util.TxEndGate
import com.commcrete.stardust.util.audio.PlayerUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap

/** Temporary diagnostic tag for the incoming-SOS investigation: `adb logcat -s SOSDebug`. */
private const val SOS_LOG_TAG = "SOSDebug"

/** SEND_SOS_INTERRUPT: one reason byte, then the 4-byte acker id. See handleSosStopped. */
private const val SOS_STOPPED_PAYLOAD_SIZE = 5

private const val TAG = "StardustPackageHandler"

/**
 * A V2 start frame that repeats the header of a transfer opened less than this long ago is the same
 * transfer arriving again, not a new one. The copies seen on a device were 13 ms apart; the window
 * only has to cover one transmission's worth of repeats, and stays short so that sending the same
 * file again a moment later is still a new transfer.
 */
private const val V2_DUPLICATE_START_WINDOW_MS = 5_000L

/**
 * How long after the last packet of a settled V2 transfer its leftover slots and header copies are
 * still taken as its tail, not a new transfer. The same gap that settles an open transfer
 * (FileReceiverV2.GAP_TIMEOUT_MS); keep the two equal.
 */
private const val V2_SETTLED_TAIL_WINDOW_MS = 30_000L

internal class StardustPackageHandler(private var clientConnection: ClientConnection? = null) {

    private val fileReceivers = ConcurrentHashMap<String, FileReceiver>()
    private val activeTransferByTransport = ConcurrentHashMap<String, String>()
    private val fileReceiversV2 = ConcurrentHashMap<String, FileReceiverV2>()
    private val activeTransferByTransportV2 = ConcurrentHashMap<String, String>()

    /**
     * The 58-byte V2 header of each open transfer (as hex) → its transfer key and when it opened.
     * Every copy of a transfer's start frame carries the same header, so this is what tells a repeat
     * from a new file whatever transport key it arrives under; see [handleDeviceFileResponse].
     * Guarded by [packageProcessingLock] with the two maps above.
     */
    private val openV2Starts = HashMap<String, Pair<String, Long>>()

    /**
     * Transfer keys of V2 receivers opened by data packets whose start was lost; each leaves this
     * set when a header copy reaches it. Guarded by [packageProcessingLock].
     */
    private val headerlessV2 = HashSet<String>()

    /**
     * Transport key → the V2 transfer that last settled on it. A transfer can decode before its
     * last slot; the slots and header copies still on the air must not open a second receiver,
     * which would fail as MISSING. Guarded by [packageProcessingLock].
     */
    private val settledV2ByTransport = HashMap<String, SettledV2>()

    /**
     * [headerKey] of a settled V2 transfer; when a packet of it was last seen; the highest slot
     * index seen. Slots go out in index order, so a lower one is the sender starting again.
     */
    private data class SettledV2(val headerKey: String, val lastSeenMs: Long, val lastIndex: Int)
    private val fileTransferCounter = AtomicLong(0)
    private val packageProcessingLock = Any()
    private val handlerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runnable : Runnable = Runnable { synchronized(packageProcessingLock) { savedPackage = null } }
    private val handler : Handler = Handler(Looper.getMainLooper())
    private var savedPackage : StardustPackage? = null

    /** Per-packet lines (duplicates, unknown events) log once per link; reset in [cleanupOnDisconnect]. */
    private val logOnce = LogOnce()

    /** Per-file-package lines log once per transfer; reset when a transfer starts and on disconnect. */
    private val fileLogOnce = LogOnce()

    /**
     * Its own scope, not [handlerScope]: [cleanupOnDisconnect] cancels handlerScope's children,
     * which would kill the assembler's consumer before it could settle the texts still open.
     */
    private val textAssembler = IncomingTextAssembler(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        sink = object : IncomingTextAssembler.Sink {
            override suspend fun open(pkg: StardustAPIPackage, text: String): Long? =
                DataManager.getAppRepo().saveMessage(pkg, MessageExtraData.Text(text), MessageState.RECEIVING)

            override suspend fun append(messageId: Long, text: String) {
                DataManager.getAppRepo().updateIncomingTextInFlight(messageId, text)
            }

            override suspend fun complete(messageId: Long?, pkg: StardustAPIPackage, text: String) {
                if (messageId != null) {
                    DataManager.getAppRepo().markIncomingTextReceived(messageId, text, pkg.requireAck)
                } else {
                    DataManager.getAppRepo().saveMessage(
                        pkg, MessageExtraData.Text(text, locationRequested = pkg.requireAck), MessageState.RECEIVED,
                    )
                }
                PlayerUtils.playNotificationSound()
                DataManager.getCallbacks()?.receiveMessage(pkg.copy(isLast = true), text)
            }

            override suspend fun abandon(
                messageId: Long?,
                pkg: StardustAPIPackage,
                text: String,
                failure: FileReceiver.FileFailure,
            ) {
                // RECEIVED with the reason, not FAILED: part of a message did arrive, so it is
                // unread news like any other; the reason is what says it stops short.
                if (messageId != null) {
                    DataManager.getAppRepo().markIncomingTextIncomplete(messageId, text, failure)
                } else {
                    DataManager.getAppRepo().saveMessage(
                        pkg, MessageExtraData.Text(text, failure = failure), MessageState.RECEIVED,
                    )
                }
                // Announced like any received message: the host learns it is incomplete from the
                // failure on the row. Dropping the callback would make an inbound message silent.
                PlayerUtils.playNotificationSound()
                DataManager.getCallbacks()?.receiveMessage(pkg.copy(isLast = true), text)
            }
        },
    )

    private fun resetTimer() {
        handler.removeCallbacks(runnable)
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed(runnable, 1000)
    }

    /**
     * Records every receive still in flight as
     * [FileReceiver.FileFailure.DISCONNECTED]. The session is gone, so no further
     * package, completion or failure will ever be reported for them and each would
     * otherwise disappear without trace.
     *
     * Safe to call more than once and alongside [cleanupOnDisconnect]: a receiver
     * settles its outcome only once.
     */
    internal fun failInFlightFileReceivers() {
        val v1 = fileReceivers.size
        val v2 = fileReceiversV2.size
        if (v1 + v2 == 0) return
        StardustLog.w(LogType.FILES, TAG, "device disconnected — failing $v1 V1 and $v2 V2 incoming file transfer(s) in flight")
        fileReceivers.values.forEach { it.failOnDisconnect() }
        fileReceiversV2.values.forEach { it.failOnDisconnect() }
    }

    /**
     * Ends every multi-part text still being received, as RECEIVED with the parts that
     * arrived and the reason it is incomplete: with the session gone no further part — LAST
     * included — can join them. Safe to
     * call more than once.
     */
    internal fun settleInFlightTexts() = textAssembler.settleAll()

    internal fun cleanupOnDisconnect() {
        settleInFlightTexts()
        // No batch outlives the session: the next packet of anything looks its ids up afresh.
        PacketIdBatches.shared.clear()
        handlerScope.coroutineContext.cancelChildren()
        synchronized(packageProcessingLock) {
            savedPackage = null
            // Settle the in-flight receives BEFORE disposing them: dispose() drops a
            // receiver without recording anything, so failing afterwards would be too
            // late for the transfers this teardown is killing.
            failInFlightFileReceivers()
            // Dispose all active receivers to stop their internal Handler timers,
            // regardless of which user/transport they belong to.
            fileReceivers.values.forEach { it.dispose() }
            fileReceivers.clear()
            activeTransferByTransport.clear()
            fileReceiversV2.values.forEach { it.dispose() }
            fileReceiversV2.clear()
            activeTransferByTransportV2.clear()
            openV2Starts.clear()
            headerlessV2.clear()
            settledV2ByTransport.clear()
        }
        handler.removeCallbacks(runnable)
        handler.removeCallbacksAndMessages(null)
        logRepeats(logOnce.reset())
        logRepeats(fileLogOnce.reset())
    }

    /** One summary line for the lines [LogOnce] held back; counts and keys only. */
    private fun logRepeats(repeats: Map<String, Int>) {
        if (repeats.isNotEmpty()) StardustLog.i(LogType.PACKETS, TAG, "repeated log lines held back: $repeats")
    }

    fun handleStardustPackage(bittelPackage: StardustPackage?, randomID: String) {
        val mPackage = bittelPackage ?: run {
            StardustLog.w(LogType.PACKETS, "ConfigDebug", "handleStardustPackage bittelPackage=NULL (dropped) id=$randomID")
            return
        }
        // Per-packet: keep at d.
        StardustLog.d(LogType.PACKETS, "ConfigDebug") { "handleStardustPackage ENTER opCode=${mPackage.stardustOpCode} id=$randomID savedOpCode=${savedPackage?.stardustOpCode}" }

        if (isSosOpCode(mPackage.stardustOpCode)) {
            StardustLog.d(LogType.SOS, SOS_LOG_TAG) {
                "INBOUND op=${mPackage.stardustOpCode} " +
                    "(0x${Integer.toHexString(mPackage.stardustOpCode.codeID)}) id=$randomID " +
                    "dataSize=${mPackage.data?.size}"
            }
        }

        val isRadioEvent = mPackage.stardustOpCode == StardustPackageUtils.StardustOpCode.RECEIVE_APP_EVENT
        if (isRadioEvent) {
            // Per-packet: keep at d.
            StardustLog.d(LogType.PACKETS, AppEvents.TX_RX_TRACE) { "sdk raw event in id=$randomID data=[${mPackage.data?.take(2)?.joinToString(",")}]" }
        }

        synchronized(packageProcessingLock) {
            if (isDuplicate(mPackage)) {
                // Can fire per packet (a radio repeating a burst): once per opCode per link; the
                // repeats are counted in the summary cleanupOnDisconnect logs.
                if (logOnce.first("duplicate-${mPackage.stardustOpCode}")) {
                    StardustLog.w(LogType.PACKETS, "ConfigDebug", "handleStardustPackage -> isDuplicate == true for $randomID (opCode=${mPackage.stardustOpCode})")
                }
                if (isRadioEvent) StardustLog.w(LogType.PACKETS, AppEvents.TX_RX_TRACE, "sdk raw event id=$randomID DROPPED: duplicate")
                if (isSosOpCode(mPackage.stardustOpCode)) {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,"INBOUND DROPPED as duplicate: op=${mPackage.stardustOpCode} id=$randomID")
                }
                resetTimer()
                return
            }

            cachePackageIfNeeded(mPackage)
            logIncomingPackage(mPackage, randomID)
            // Liveness (PortUtils.onTrafficReceived) is signalled upstream in
            // StardustPackageUtils.handlePackageReceived. It was here, but this point is past the
            // isDuplicate early-return above and only sees fully reassembled packages — so a
            // repeated frame, or bytes that never completed one, counted as silence despite being
            // the radio plainly talking to us.
        }

        handlerScope.launch {
            swapAddressesIfSendInGroup(mPackage)

            if (mPackage.stardustControlByte.stardustMessageType == StardustControlByte.StardustMessageType.SNIFFED) {
                // TODO: Handle Sniffed message
                if (isSosOpCode(mPackage.stardustOpCode)) {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,"INBOUND DROPPED as SNIFFED: op=${mPackage.stardustOpCode} id=$randomID")
                }
                // Routine on a busy net (other radios' traffic overheard), so d, not w.
                if (isRadioEvent) StardustLog.d(LogType.PACKETS, AppEvents.TX_RX_TRACE) { "sdk raw event id=$randomID DROPPED: sniffed" }
                return@launch
            }

            if (StardustInitConnectionHandler.onIncoming(mPackage)) {
                if (isSosOpCode(mPackage.stardustOpCode)) {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,"INBOUND CONSUMED by init handler: op=${mPackage.stardustOpCode} id=$randomID")
                }
                if (isRadioEvent) StardustLog.w(LogType.PACKETS, AppEvents.TX_RX_TRACE, "sdk raw event id=$randomID DROPPED: consumed by init handler")
                // Per-packet: keep at d.
                StardustLog.d(LogType.PACKETS, "ConfigDebug") { "handleStardustPackage -> StardustInitConnectionHandler.onIncoming for $randomID" }
                synchronized(packageProcessingLock) { resetTimer() }
                return@launch
            }
            StardustLog.d(LogType.PACKETS, "InitHandler") { "not handled by init handler" }

            // Per-packet: keep at d.
            StardustLog.d(LogType.PACKETS, "ConfigDebug") { "handleStardustPackage -> dispatchPackage for $randomID" }
            dispatchPackage(mPackage, randomID)
            synchronized(packageProcessingLock) { resetTimer() }
        }
    }

    /**
     * Diagnostic only: the opcodes an SOS can arrive under, so the investigation log can
     * follow one from the inbound entry point to the database row.
     */
    private fun isSosOpCode(opCode: StardustPackageUtils.StardustOpCode): Boolean =
        opCode == StardustPackageUtils.StardustOpCode.RECEIVE_SOS_INTERRUPT ||
            opCode == StardustPackageUtils.StardustOpCode.SEND_SOS_INTERRUPT ||
            opCode == StardustPackageUtils.StardustOpCode.RECEIVE_SOS ||
            opCode == StardustPackageUtils.StardustOpCode.SOS ||
            opCode == StardustPackageUtils.StardustOpCode.SOS_ACK

    /**
     * Returns true if [mPackage] is an exact duplicate of the last saved package, from the same
     * source to the same destination. [StardustPackage.isEqual] ignores the addresses (and is
     * public, so its meaning stays), which made the same text or audio frame from two senders
     * within a second one message; the address check is made here instead.
     */
    private fun isDuplicate(mPackage: StardustPackage): Boolean =
        savedPackage?.let {
            mPackage.isEqual(it) &&
                mPackage.sourceBytes.contentEquals(savedSourceBytes) &&
                mPackage.destinationBytes.contentEquals(savedDestinationBytes)
        } ?: false

    /**
     * [savedPackage]'s addresses as they arrived, copied when it is cached. Not read off
     * savedPackage itself: [swapAddressesIfSendInGroup] later swaps that same object's source and
     * destination for a group send, while the next packet is compared before its own swap.
     * Always set together with savedPackage, under [packageProcessingLock].
     */
    private var savedSourceBytes: Array<Int>? = null
    private var savedDestinationBytes: Array<Int>? = null

    /** Caches the package unless it is a high-frequency no-op opcode (ping / port update). */
    private fun cachePackageIfNeeded(mPackage: StardustPackage) {
        if (mPackage.stardustOpCode != StardustPackageUtils.StardustOpCode.PING_RESPONSE &&
            mPackage.stardustOpCode != StardustPackageUtils.StardustOpCode.UPDATE_PORT_RESPONSE &&
            mPackage.stardustOpCode != StardustPackageUtils.StardustOpCode.RECEIVE_APP_EVENT) {
            savedPackage = mPackage
            savedSourceBytes = mPackage.sourceBytes.copyOf()
            savedDestinationBytes = mPackage.destinationBytes.copyOf()
        }
    }

    private fun logIncomingPackage(mPackage: StardustPackage, randomID: String) {
        // Per-packet: keep at d.
        StardustLog.d(LogType.PACKETS, "IncomingPackage") { "op: ${mPackage.stardustOpCode}" }
        StardustLog.d(LogType.PACKETS, ClientConnection.LOG_TAG) { "handlePackageReceivedbyteArray $randomID: ${mPackage.stardustOpCode}" }
    }

    /** Swaps source/destination bytes when the destination belongs to a local group. */
    private suspend fun swapAddressesIfSendInGroup(mPackage: StardustPackage) {
        if (GroupsUtils.isLocalGroupId(mPackage.getDestAsString())) {
            val srcBytes = mPackage.sourceBytes
            mPackage.sourceBytes = mPackage.destinationBytes
            mPackage.destinationBytes = srcBytes
        }
    }

    /** Routes [mPackage] to the appropriate handler based on its opcode. */
    private fun dispatchPackage(mPackage: StardustPackage, randomID: String) {
        val control = mPackage.stardustControlByte
        when (mPackage.stardustOpCode) {
            StardustPackageUtils.StardustOpCode.SEND_MESSAGE -> {
                if (control.stardustPackageType == StardustControlByte.StardustPackageType.DATA)
                    handleText(mPackage)
                else
                    handlePTT(mPackage)
            }
            StardustPackageUtils.StardustOpCode.SEND_PTT                         -> handlePTT(mPackage)
            StardustPackageUtils.StardustOpCode.SEND_PTT_AI                      -> handlePTTAI(mPackage)
            StardustPackageUtils.StardustOpCode.REQUEST_LOCATION                 -> handleLocationRequested(mPackage, randomID)
            StardustPackageUtils.StardustOpCode.RECEIVE_LOCATION                 -> handleLocationReceived(mPackage)
            StardustPackageUtils.StardustOpCode.GET_ADDRESSES                    -> handleAddressesReceived(mPackage)
            StardustPackageUtils.StardustOpCode.READ_CONFIGURATION_RESPONSE,
            StardustPackageUtils.StardustOpCode.READ_STATUS                      -> handleConfiguration(mPackage)
            StardustPackageUtils.StardustOpCode.RECEIVE_VERSION                  -> ConfigurationUtils.handleVersion(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_POLYGON_FREQ_RESPONSE     -> handleUpdatePolygonFreqResponse(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_ADDRESS_RESPONSE          -> handleUpdateAddressResponse(mPackage)
            StardustPackageUtils.StardustOpCode.SEND_FILE                        -> handleDeviceFileResponse(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_POLYGON_INTERRUPT         -> handleUpdatePolygonFreq()
            StardustPackageUtils.StardustOpCode.SEND_DATA_RESPONSE               -> {
                DataManager.getClientConnection().handleAckReceived()
                handleLocationReceived(mPackage)
            }
            StardustPackageUtils.StardustOpCode.GET_POLYGON_RESPONSE             -> handleUpdatePolygonFreq()
            StardustPackageUtils.StardustOpCode.SAVE_CONFIG_RESPONSE             -> handleSaveConfigResponse(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_BITTEL_VERSION_RESPONSE   -> handleDeviceUpdateResponse(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_BITTEL_VERSION_PACKAGE_RESPONSE -> handleUpdateDataResponse(mPackage)
            StardustPackageUtils.StardustOpCode.GET_BITTEL_BOOT_ADDRESS_RESPONSE -> handleGetDeviceBootAddressResponse(mPackage)
            StardustPackageUtils.StardustOpCode.PING_RESPONSE                    -> handlePingResponse(mPackage)
            StardustPackageUtils.StardustOpCode.GET_BITTEL_LOGS_RESPONSE         -> handleDeviceLog(mPackage)
            StardustPackageUtils.StardustOpCode.SET_ADMIN_MODE_RESPONSE          -> handleAdminModeResponse()
            StardustPackageUtils.StardustOpCode.ADD_GROUPS_RESPONSE              -> handleAddGroupsResponse()
            StardustPackageUtils.StardustOpCode.DELETE_GROUPS_RESPONSE           -> handleDeleteGroupsResponse()
            StardustPackageUtils.StardustOpCode.RECEIVE_SOS_INTERRUPT            -> handleRealSOS(mPackage)
            StardustPackageUtils.StardustOpCode.SOS_ACK                          -> handleSOSAck(mPackage)
            StardustPackageUtils.StardustOpCode.SEND_SOS_INTERRUPT               -> handleSosStopped(mPackage)
            StardustPackageUtils.StardustOpCode.RECEIVE_SOS                      -> OwnSosSender.onRadioReply(mPackage.data)
            StardustPackageUtils.StardustOpCode.RECEIVE_APP_EVENT                -> handleAppEvent(mPackage)
            StardustPackageUtils.StardustOpCode.UPDATE_PRESET_DATA,
            StardustPackageUtils.StardustOpCode.SOS_DESTINATION_UPDATED           -> getConfiguration()
            else -> {
                // Diagnostic: an SOS opcode the dispatcher has no branch for dies here without
                // trace. Restricted to the SOS family so the routine no-op opcodes do not spam
                // the log.
                if (isSosOpCode(mPackage.stardustOpCode)) StardustLog.d(LogType.SOS, SOS_LOG_TAG,
                    "unhandled opCode=${mPackage.stardustOpCode} " +
                        "(0x${Integer.toHexString(mPackage.stardustOpCode.codeID)}) " +
                        "dataSize=${mPackage.data?.size}"
                )
            }
        }
    }

    private fun handleAppEvent(mPackage: StardustPackage) {
        val eventPackage = StardustAppEventParser().parseAppEvent(mPackage)
        // Own tag so the TX/RX event timing is one logcat filter (`adb logcat -s AppEvent`),
        // once PACKETS is switched to debug.
        // Per-packet (one radio event per TX/RX packet): keep at d.
        StardustLog.d(LogType.PACKETS, "AppEvent") { "type=${eventPackage.eventType} xcvr=${eventPackage.xcvr}" }
        // Per-packet: keep at d.
        StardustLog.d(LogType.PACKETS, AppEvents.TX_RX_TRACE) { "sdk parsed ${eventPackage.eventType} xcvr=${eventPackage.xcvr}" }
        if (eventPackage.eventType == null) {
            // Per event while the firmware sends a type this SDK cannot parse: once per link.
            if (logOnce.first("unknown-event")) {
                StardustLog.w(LogType.PACKETS, AppEvents.TX_RX_TRACE, "sdk event type unknown/unparsed, dataSize=${mPackage.data?.size}")
            }
            StardustLog.d(LogType.PACKETS, AppEvents.TX_RX_TRACE) { "sdk event type unknown/unparsed, data=[${mPackage.data?.take(2)?.joinToString(",")}]" }
        }

        eventPackage.let { sdPackage ->
            when (sdPackage.eventType) {
                RXSuccess, RXFail, TXStart, TXFinish, TXBufferFull, TxEnd -> {
                    ConfigurationUtils.setStardustCarrierFromEvent(sdPackage)
                    // Null here means the host will ignore it: xcvr is not in the selected preset.
                    // Per-packet: keep at d.
                    StardustLog.d(LogType.PACKETS, AppEvents.TX_RX_TRACE) { "sdk ${sdPackage.eventType} xcvr=${sdPackage.xcvr} -> carrier ${sdPackage.carrier?.index}" }
                    // A multi-package send waiting on this transmission can move on now.
                    // xcvr is the transceiver's position in the preset — the same index the
                    // senders' Carrier carries (CarriersUtils.getCarriersByPreset).
                    // TxEnd and TXFinish both end a transmission (TXFinish when the queue is now
                    // empty — the usual case, since senders hand over one package at a time).
                    if (sdPackage.eventType == TxEnd || sdPackage.eventType == TXFinish) {
                        // The name must stay "TXFinish": TxEndGate.FINISH_EVENT matches on it.
                        TxEndGate.onTxEnd(sdPackage.xcvr, sdPackage.eventType.toString())
                    }
                }
                PresetChange -> {
                    sdPackage.getCurrentPreset()?.let {
                        ConfigurationUtils.setCurrentPresetLocal(it)
                        ConfigurationUtils.setDefaults()
                    }
                    // The radio also sends this for an edit in place (RD / F changed on the current
                    // preset), and nothing else follows: the switch above uses the cached config, so
                    // re-read it, as UPDATE_PRESET_DATA does.
                    StardustLog.i(LogType.CONFIG, "ConfigDebug", "PresetChange -> re-reading configuration")
                    getConfiguration()
                }
                ArmDelete -> {
                    if(sdPackage.armDelete == ArmDelete.type) {
                        EraseUtils.handleArm()
                    }
                }
                Delete -> {
                    if(sdPackage.armDelete == Delete.type) {
                        EraseUtils.handleDelete()
                    }
                }
                PartialEraseFinished -> {}

                null -> {}
            }
            StardustLog.d(LogType.PACKETS, "AppEvent") { "eventType: ${sdPackage.eventType}" }
            // This user's SOS counts as sent only once the radio reports transmitting it.
            OwnSosSender.onTxEvent(sdPackage.eventType, sdPackage.xcvr)
            AppEvents.updateAppEvents(sdPackage)
            val rssiReportSource = SharedPreferencesUtil.getRSSIReportSource()
            if(sdPackage.senderID.equals(rssiReportSource, true)) {
                AppEvents.updateRssiSignalChanged(
                    StardustAppEventPackage.RSSIPackage(
                        rssi = sdPackage.deviceConnectionRssi,
                        signalRssi = sdPackage.signalRssi,
                        snr = sdPackage.snr,
                        carrier = sdPackage.carrier
                ))
            }
        }
    }

    /**
     * An ack settles the SOS this user already sent — it is not a message of its own, so
     * nothing is inserted here. [pkg] carries who acknowledged (the individual member, for
     * a group SOS) and the chat the ack resolved to; the repository matches those back to
     * the SOS row and appends the acker to it.
     */
    private fun handleSOSAck(mPackage: StardustPackage, ackedBy: String? = null) {
        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage)
            ?.let { if (ackedBy != null) it.copy(senderId = ackedBy) else it }
            ?: return

        handlerScope.launch {
            try {
                DataManager.getAppRepo().recordSosAck(
                    chatId = pkg.chatId,
                    ackedBy = pkg.senderId,
                )
            } catch (e: Exception) {
                StardustLog.e("StardustPackageHandler", "Failed to record SOS ack", e)
            }
            DataManager.getCallbacks()?.handleSOSAck(pkg)
        }
    }

    /**
     * The local radio's "SOS send process ended" (SEND_SOS_INTERRUPT 0xF9, per the firmware spec).
     * The radio repeats an SOS every 30 s and sends this after the 7th round, or when it stops
     * earlier. The payload, observed on device (the spec does not break it down):
     *
     *  - `[0, 0,0,0,0]` — ended with no ack: after its last round, AND when cancelled on the radio
     *    (both seen with this payload, so it cannot tell them apart). Not a cancel: filing it as
     *    one marked every SOS that ran its course "cancelled from device", and the host answered
     *    it with a cancel of its own. Reported as [StardustAPICallbacks.onOwnSosEnded].
     *  - `[1, id]` — stopped by an ack from `id`, a 4-byte id least-significant byte first, the
     *    same order the packet's own source and destination use.
     *
     * Reading the stop by its sender alone (always this radio) filed a confirmation as a cancel
     * on the device. And it is the ONLY signal of a confirmation for an SOS raised from the radio's
     * own button: no SOS_ACK reaches the app then.
     *
     * `[1, this user's App ID]` is the echo of this app's own ack — its cancel, or its answer to a
     * confirmation already handled — so nothing new happened and nothing is recorded or raised.
     */
    private fun handleSosStopped(mPackage: StardustPackage) {
        // The radio's own SOS is over, however it ended — the one signal that is always about
        // this user's SOS, unlike an inbound SOS_ACK.
        OwnSosSender.onEnded()
        val data = mPackage.data
        val byAck = data != null && data.size >= SOS_STOPPED_PAYLOAD_SIZE && data[0] == 1
        if (!byAck) {
            handlerScope.launch { DataManager.getCallbacks()?.onOwnSosEnded() }
            return
        }
        val acker = with(mPackage) { intArrayToHexString(data!!.sliceArray(1..4)).getSrcDestMin4Bytes() }
        val me = normalizeIdOrNull(RegisteredUserUtils.currentUserFlow.value?.appId)
        // Not silent by accident: this is the radio confirming an ack this app sent, already acted on.
        if (normalizeIdOrNull(acker) == me) return
        handleSOSAck(mPackage, ackedBy = acker)
    }

    private fun handleDeviceUpdateResponse(mPackage: StardustPackage) {
        if(mPackage.isAck() && StardustUpdateProcess.isProcessRunning){
            StardustUpdateProcess.startSendingUpdateData()
        }
    }

    private fun handleUpdateDataResponse(mPackage: StardustPackage) {
        if(mPackage.isAck() && StardustUpdateProcess.isProcessRunning) {
            StardustUpdateProcess.startSendingUpdateData()
        } else {
            StardustUpdateProcess.cancelProcess()
            // TODO: get Data at position 1 and handle text errors
        }
    }

    private fun handleGetDeviceBootAddressResponse(mPackage: StardustPackage) {
        StardustUpdateProcess.sendInitUpdateProcess(mPackage.data)
    }

    private fun handlePingResponse(mPackage: StardustPackage) {
        DataManager.getPortUtils().onPingReceived()
        val deviceBatteryPackage = StardustBatteryParser().parseBattery(mPackage)
        val missingGroups = StardustGroupStatusParser().parseGroupStatus(mPackage)
        AppEvents.updateBattery(deviceBatteryPackage)
        if(missingGroups) {
            GroupsUtils.sendAddAllGroups()
        }
    }

    private fun handleAdminModeResponse() {
        // BLE and USB are mutually exclusive by design. Dispatch to the transport-specific
        // port-mode command — never the wrong one, since the two methods do OPPOSITE things
        // (BLE keeps the radio in BLE mode; USB switches it to USB mode / disables BLE).
        if (BleManager.isUsbEnabled()) {
            BittelUsbManager2.setUsbPortModeOnRadio()
            StardustLog.d(LogType.CONNECTION, "startUpdatingPort", "USB session → setUsbPortModeOnRadio")
        } else if (BleManager.isBluetoothConnected()) {
            DataManager.getClientConnection().setBlePortModeOnRadio()
            StardustLog.d(LogType.CONNECTION, "startUpdatingPort", "BLE session → setBlePortModeOnRadio")
        }
    }

    private fun handleDeleteGroupsResponse() {
        GroupsUtils.sendAddAllGroups()
    }

    private fun handleAddGroupsResponse() {
        getConfiguration()
    }

    private fun getConfiguration() {
        val (src, dst) = requireLocalSrcDst() ?: return

        val configurationPackage = StardustPackageUtils.getStardustPackage(
            source = src,
            destination = dst,
            stardustOpCode = StardustPackageUtils.StardustOpCode.READ_STATUS)

        clientConnection?.addMessageToQueue(configurationPackage)
    }

    private fun handleSaveConfigResponse(mPackage: StardustPackage) {
        if(mPackage.isAck() && StardustPolygonChange.isProcessRunning){
            StardustPolygonChange.updateServerOfSaveConfigSuccess()
        }
    }

    private fun handleUpdateAddressResponse (mPackage: StardustPackage) {
        if(mPackage.isAck()) {
            GroupsUtils.sendDeleteAllGroups()
            DataManager.getClientConnection().removeConnectionTimer()
        }
    }

    private fun handleDeviceFileResponse(mPackage: StardustPackage) {
        val data = mPackage.data ?: return
        val sig    = listOf(83, 84, 82)  // "STR"
        val sigV2  = listOf(83, 84, 49)  // "ST1"

        val parser   = StardustFileStartParser()
        val parserV2 = StardustFileStartParserV2()
        // transportKey is unique per (source, dest, delivery) – each sender gets its own slot,
        // so concurrent transfers from different users are fully independent.
        val transportKey = FileReceiver.getUniqueKey(mPackage)

        fun registerReceiver(startData: StardustFileStartPackage) {
            // A new transfer: the "no transfer open" line may log again.
            logRepeats(fileLogOnce.reset())
            // V1 data packages can look like V2 ones, so a V1 transfer whose start was lost may have
            // opened a header-less V2 receiver here. The V2 route is checked first and would take
            // this transfer's packages.
            synchronized(packageProcessingLock) {
                settledV2ByTransport.remove(transportKey)
                activeTransferByTransportV2[transportKey]?.takeIf { it in headerlessV2 }?.let { key ->
                    activeTransferByTransportV2.remove(transportKey, key)
                    headerlessV2.remove(key)
                    fileReceiversV2.remove(key)?.dispose()
                }
            }
            val startedAtMs = System.currentTimeMillis()
            val transferKey = FileReceiver.transferId(
                transportKey = transportKey,
                senderId = mPackage.senderId,
                chatId = mPackage.chatId,
                start = startData,
                startedAtMs = startedAtMs,
                sequence = fileTransferCounter.incrementAndGet(),
            )
            val receiver = FileReceiver(startData, mPackage, transferKey, startedAtMs) {
                // Completion callback: only clean up if this transfer is still the active one
                // for this transport (guards against stale callbacks from replaced receivers).
                synchronized(packageProcessingLock) {
                    val activeKey = activeTransferByTransport[transportKey]
                    if (activeKey == transferKey) {
                        fileReceivers.remove(transferKey)
                        activeTransferByTransport.remove(transportKey, transferKey)
                    }
                }
            }

            // Replace any previous transfer on this transport (same user restarting).
            // Receivers from OTHER transports (other users) are unaffected.
            val previousKey = activeTransferByTransport.put(transportKey, transferKey)
            if (previousKey != null && previousKey != transferKey) {
                // Settled from what arrived before it goes: its last packages may be lost, and
                // nothing else would report it — see settleOnReplace.
                fileReceivers.remove(previousKey)?.let {
                    it.settleOnReplace()
                    it.dispose()
                }
            }
            fileReceivers[transferKey] = receiver
            // A start no file can be built from still replaces the previous transfer (the sender
            // did start over) but is recorded as failed at once; its packages are dropped.
            if (!FileReceiver.isValidStart(startData)) {
                receiver.failInvalidStart()
                return
            }
            // After the replaced transfer has been disposed, so the row this writes is never the
            // one that dispose goes on to delete. Writes the in-flight row the conversation shows
            // while the packages arrive.
            receiver.start()
        }

        /**
         * Whether a packet on this transport belongs to the V2 transfer that last settled on it:
         * within [V2_SETTLED_TAIL_WINDOW_MS] of its last packet, and for a header copy the same
         * header ([headerKey]); for a data packet ([rsIndex]) a slot not below the last one seen —
         * a lower one is the same file sent again. A match extends the window. Call under
         * [packageProcessingLock].
         */
        fun isSettledV2Tail(headerKey: String?, rsIndex: Int?, nowMs: Long): Boolean {
            val settled = settledV2ByTransport[transportKey] ?: return false
            val isTail = nowMs - settled.lastSeenMs <= V2_SETTLED_TAIL_WINDOW_MS &&
                (headerKey == null || headerKey == settled.headerKey) &&
                (rsIndex == null || rsIndex >= settled.lastIndex)
            if (!isTail) {
                settledV2ByTransport.remove(transportKey)
                return false
            }
            settledV2ByTransport[transportKey] = settled.copy(
                lastSeenMs = nowMs,
                lastIndex = maxOf(settled.lastIndex, rsIndex ?: 0),
            )
            return true
        }

        /**
         * Opens a V2 receiver on this transport, replacing the one open there. Call under
         * [packageProcessingLock].
         */
        fun openV2Receiver(transferKey: String, startedAtMs: Long): FileReceiverV2 {
            // A new transfer: the "no transfer open" line may log again.
            logRepeats(fileLogOnce.reset())
            settledV2ByTransport.remove(transportKey)
            val receiver = FileReceiverV2(mPackage, transferKey, startedAtMs) { settled ->
                synchronized(packageProcessingLock) {
                    // Settled with a header (received, or rebuilt from parity): every transport
                    // routed to it keeps its tail out of a new receiver, see settledV2ByTransport.
                    val settledHeader = settled.headerKey
                    if (settledHeader != null) {
                        val nowMs = System.currentTimeMillis()
                        activeTransferByTransportV2.filterValues { it == transferKey }.keys.forEach {
                            settledV2ByTransport[it] = SettledV2(settledHeader, nowMs, settled.highestIndex)
                        }
                    }
                    val activeKey = activeTransferByTransportV2[transportKey]
                    if (activeKey == transferKey) {
                        fileReceiversV2.remove(transferKey)
                        activeTransferByTransportV2.remove(transportKey, transferKey)
                    }
                    // Transports that were pointed at this receiver by a repeated start: left
                    // behind, each would keep routing that sender's packages to a receiver that
                    // is gone and keep V1 packages from reaching the V1 path.
                    activeTransferByTransportV2.values.removeAll { it == transferKey }
                    openV2Starts.values.removeAll { it.first == transferKey }
                    headerlessV2.remove(transferKey)
                }
            }
            val previousKey = activeTransferByTransportV2.put(transportKey, transferKey)
            if (previousKey != null && previousKey != transferKey) {
                headerlessV2.remove(previousKey)
                // Settled from what arrived before it goes: its last packets may be lost, and
                // nothing else would report it — see settleOnReplace.
                fileReceiversV2.remove(previousKey)?.let {
                    it.settleOnReplace()
                    it.dispose()
                }
            }
            fileReceiversV2[transferKey] = receiver
            return receiver
        }

        /**
         * V2 data with no transfer open on this transport: the start was lost. Opens a receiver
         * that holds the packets until a header copy arrives (one follows slot 3, 9, 27, …), so
         * the slots before it still count.
         */
        fun openHeaderlessV2Receiver(dp: V2DataPacket) {
            val nowMs = System.currentTimeMillis()
            synchronized(packageProcessingLock) {
                // Another thread may have opened one since the routing check.
                activeTransferByTransportV2[transportKey]?.let { fileReceiversV2[it] }?.let {
                    it.addDataPacket(dp)
                    return
                }
                if (isSettledV2Tail(headerKey = null, rsIndex = dp.rsIndex, nowMs = nowMs)) {
                    if (fileLogOnce.first("v2-tail")) {
                        StardustLog.d(LogType.FILES, TAG) { "V2 packets after their transfer settled; dropped" }
                    }
                    return
                }
                val transferKey = FileReceiverV2.headerlessTransferId(
                    transportKey = transportKey,
                    startedAtMs = nowMs,
                    sequence = fileTransferCounter.incrementAndGet(),
                )
                val receiver = openV2Receiver(transferKey, nowMs)
                headerlessV2.add(transferKey)
                StardustLog.i(LogType.FILES, TAG, "V2 packets with no start; held for a header copy")
                receiver.addDataPacket(dp)
            }
        }

        fun registerV2Receiver(hd: V2HeaderData) {
            val startedAtMs = System.currentTimeMillis()
            val headerKey = FileReceiverV2.headerKeyOf(hd.headerVector)
            // Check and register as one step: copies of a start frame can be handled on different
            // threads at the same moment, and each would otherwise open its own receiver — and so its
            // own chat row — for the one file.
            synchronized(packageProcessingLock) {
                if (hd.copyLevel > 0) {
                    // Copy-header: route to the existing receiver if one is open.
                    val activeKey = activeTransferByTransportV2[transportKey]
                    val active = activeKey?.let { fileReceiversV2[it] }
                    if (activeKey != null && active != null) {
                        if (headerlessV2.remove(activeKey)) {
                            // The receiver opened by data packets gets its header: its row appears
                            // and the held slots replay.
                            openV2Starts[headerKey] = activeKey to startedAtMs
                            StardustLog.i(LogType.FILES, TAG, "V2 start lost; header copy ${hd.copyLevel} recovered the transfer")
                        }
                        active.addHeaderPacket(hd)
                        return
                    }
                    if (isSettledV2Tail(headerKey = headerKey, rsIndex = null, nowMs = startedAtMs)) {
                        StardustLog.d(LogType.FILES, TAG) { "V2 header copy after its transfer settled; dropped" }
                        return
                    }
                    // No receiver: the start and every packet before this copy were lost. Opened
                    // as the start would have opened it; the copy carries the same header.
                    StardustLog.i(LogType.FILES, TAG, "V2 start lost; transfer opened from header copy ${hd.copyLevel}")
                }
                val openedBy = openV2Starts[headerKey]
                    ?.takeIf { (key, openedAtMs) ->
                        startedAtMs - openedAtMs < V2_DUPLICATE_START_WINDOW_MS && fileReceiversV2.containsKey(key)
                    }
                    ?.first
                if (openedBy != null) {
                    // Not dropped: this transport's data packets go to the receiver already open (it
                    // keeps one slot per index, so a packet that arrives twice counts once). The
                    // mapping goes with that receiver, see onComplete below.
                    activeTransferByTransportV2[transportKey] = openedBy
                    StardustLog.d(LogType.FILES, TAG) { "V2 start repeated for an open transfer; no second receiver" }
                    return
                }
                val transferKey = FileReceiverV2.transferId(
                    transportKey = transportKey,
                    hd = hd,
                    startedAtMs = startedAtMs,
                    sequence = fileTransferCounter.incrementAndGet(),
                )
                // Replaces a header-less receiver here too: before a first header, its packets
                // belonged to an earlier transfer.
                val receiver = openV2Receiver(transferKey, startedAtMs)
                openV2Starts[headerKey] = transferKey to startedAtMs
                receiver.addHeaderPacket(hd)
            }
        }

        when {
            data.matchesSignatureAt(1, sigV2) -> {
                parserV2.parseHeader(mPackage)?.let { hd ->
                    if (V2HeaderDropTestSwitch.shouldDrop(hd.copyLevel)) {
                        StardustLog.w(LogType.FILES, TAG, "test switch: V2 header copy ${hd.copyLevel} dropped")
                        return@let
                    }
                    registerV2Receiver(hd)
                }
            }
            data.matchesSignatureAt(1, sig) -> {
                parser.parseFileStart(mPackage)?.let { registerReceiver(it) }
            }
            data.matchesSignatureAt(0, sig) -> {
                parser.parseFileStart2(mPackage)?.let { registerReceiver(it) }
            }
            activeTransferByTransportV2.containsKey(transportKey) -> {
                parserV2.parseDataPacket(mPackage)?.let { dp ->
                    val activeKey = activeTransferByTransportV2[transportKey] ?: return@let
                    fileReceiversV2[activeKey]?.addDataPacket(dp)
                }
            }
            // V1 packages with no V1 transfer open were dropped anyway; taking the ones shaped like
            // V2 costs nothing if they turn out to be V1.
            !activeTransferByTransport.containsKey(transportKey) && parserV2.isDataPacket(mPackage) -> {
                parserV2.parseDataPacket(mPackage)?.let { openHeaderlessV2Receiver(it) }
            }
            else -> {
                StardustFileParser().parseFile(bittelPackage = mPackage)?.let { fileData ->
                    // ConcurrentHashMap.get() throws NPE on null key, so guard against missing
                    // active transfer (data packet arrived before/after a file-start packet).
                    // Dropped, but not silently: a file that never shows up is easier to trace
                    // with this in the log. The index only — no sender or file name.
                    val activeKey = activeTransferByTransport[transportKey] ?: run {
                        // Per package while no transfer is open: once per transfer, see fileLogOnce.
                        if (fileLogOnce.first("no-transfer")) {
                            StardustLog.e("FileReceiver") { "file package ${fileData.current} with no transfer open; dropped" }
                        }
                        return@let
                    }
                    fileReceivers[activeKey]?.addDataPackage(fileData)
                }
            }
        }
    }

    private fun handleUpdatePolygonFreqResponse(mPackage: StardustPackage) {
        if(mPackage.isAck()) { StardustPolygonChange.updateServerOfFreqChange() }
    }

    private fun handleUpdatePolygonFreq() {
        StardustPolygonChange.startProcess("1")
    }

    private fun handleConfiguration(mPackage: StardustPackage) {
        val result = StardustIncomingConfigurationHandler.parseAndApplyConfiguration(mPackage)
        if (!result.applied) return
        if (result.hasPresetsWithoutConfig && StardustInitConnectionHandler.isConnectedSuccessfully()) {
            listener.onInitDone(StardustInitConnectionHandler.State.PRESET_ERROR)
        }
        AdminUtils.updateBittelAdminMode()
    }

    /**
     * A typed SOS REPORT, which reaches us as a SEND_MESSAGE whose payload starts with the
     * "SOS" marker: `['S','O','S'][report type][8-byte packed location]`, optionally followed
     * by free text. That layout is what [StardustLocationParser.parseSOS] reads.
     *
     * A real SOS carries a different payload and is handled by [handleRealSOS] — the two must
     * not share a parser, see the note there.
     */
    private fun handleSOS(mPackage: StardustPackage) {
        StardustLog.d(LogType.SOS, SOS_LOG_TAG,
            "handleSOS ENTER op=${mPackage.stardustOpCode} " +
                "(0x${Integer.toHexString(mPackage.stardustOpCode.codeID)}) " +
                "len=${mPackage.length} dataSize=${mPackage.data?.size}"
        )

        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage) ?: run {
            StardustLog.w(LogType.SOS, SOS_LOG_TAG,"handleSOS DROPPED: mapper returned null (no registered app user)")
            return
        }
        StardustLog.d(LogType.SOS, SOS_LOG_TAG,
            "handleSOS mapped toGroup=${pkg.groupId != null}"
        )

        handlerScope.launch {
            try {
                val sosPackage = StardustLocationParser().parseSOS(mPackage) ?: run {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,
                        "handleSOS DROPPED: parseSOS returned null for op=${mPackage.stardustOpCode} " +
                            "dataSize=${mPackage.data?.size} " +
                            "(parseSOS needs >= 12 bytes: 'SOS' + type + 8-byte location)"
                    )
                    return@launch
                }
                StardustLog.d(LogType.SOS, SOS_LOG_TAG,
                    "handleSOS parsed type=${sosPackage.sosType}"
                )

                val rowId = SOSUtils.saveSOSMessage(
                    type = sosPackage.sosType,
                    location = sosPackage.location,
                    stardustAPIPackage = pkg,
                    state = MessageState.RECEIVED
                )
                if (rowId == null) {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,
                        "handleSOS DROPPED: repository saved no row " +
                            "(contact/chat resolution failed) toGroup=${pkg.groupId != null}"
                    )
                } else {
                    StardustLog.d(LogType.SOS, SOS_LOG_TAG,"handleSOS SAVED rowId=$rowId")
                    StardustLog.i(LogType.SOS, SOS_LOG_TAG, "SOS report received and saved")
                }

                PlayerUtils.playNotificationSound()
                val callbacks = DataManager.getCallbacks()
                callbacks?.receiveSOS(pkg, sosPackage)
                if (callbacks != null) {
                    StardustLog.i(LogType.SOS, SOS_LOG_TAG, "handleSOS forwarded to host (receiveSOS)")
                } else {
                    StardustLog.e(SOS_LOG_TAG, "handleSOS NOT forwarded: no host callbacks; the host never hears of this SOS")
                }
            } catch (e: Exception) {
                StardustLog.e(SOS_LOG_TAG, "handleSOS DROPPED: exception while handling SOS", e)
                StardustLog.e("StardustPackageHandler", "Failed to save SOS message", e)
            }
        }
    }

    /**
     * A real SOS raised on another device, which the radio reports as
     * [StardustPackageUtils.StardustOpCode.RECEIVE_SOS_INTERRUPT].
     *
     * Its payload is an 8-byte packed location and NOTHING else — no "SOS" marker and no
     * report type — so it is read by [StardustLocationParser.parseSOSReal] at offset 0.
     * Reading it with [StardustLocationParser.parseSOS] instead, as this used to, fails the
     * 12-byte minimum that layout needs and returns null: the SOS was then discarded without
     * a row, a callback or a sound. Keep the two parsers apart.
     *
     * There is no report type to record, so the row is saved with a null subtype.
     */
    private fun handleRealSOS(mPackage: StardustPackage) {
        StardustLog.d(LogType.SOS, SOS_LOG_TAG,
            "handleRealSOS ENTER op=${mPackage.stardustOpCode} " +
                "len=${mPackage.length} dataSize=${mPackage.data?.size}"
        )

        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage) ?: run {
            StardustLog.w(LogType.SOS, SOS_LOG_TAG, "handleRealSOS DROPPED: mapper returned null (no registered app user)")
            return
        }

        handlerScope.launch {
            try {
                val sosPackage = StardustLocationParser().parseSOSReal(mPackage) ?: run {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,
                        "handleRealSOS DROPPED: parseSOSReal returned null, " +
                            "dataSize=${mPackage.data?.size} (needs >= 8 bytes of packed location)"
                    )
                    return@launch
                }

                // This user's own radio raised it from its button: file it where an app-raised SOS
                // goes, the SOS destination's chat. Filed as received it is addressed to this
                // user's own App ID, which created a contact named after it. With no destination
                // configured it is filed as before rather than not at all.
                val ownRadio = RegisteredUserUtils.selfIdentity().deviceId
                    ?.let { it == normalizeIdOrNull(pkg.senderId) } == true
                val filed = if (ownRadio) SOSUtils.buildSosMessagePackage(pkg.senderId) ?: pkg else pkg
                val rowId = SOSUtils.saveSOSMessage(
                    type = null,
                    location = sosPackage.location,
                    stardustAPIPackage = filed,
                    state = MessageState.RECEIVED
                )
                if (rowId == null) {
                    StardustLog.w(LogType.SOS, SOS_LOG_TAG,
                        "handleRealSOS DROPPED: repository saved no row " +
                            "(contact/chat resolution failed) toGroup=${pkg.groupId != null}"
                    )
                } else {
                    StardustLog.d(LogType.SOS, SOS_LOG_TAG,
                        "handleRealSOS SAVED rowId=$rowId toGroup=${pkg.groupId != null}"
                    )
                    StardustLog.i(LogType.SOS, SOS_LOG_TAG, "real SOS received and saved toGroup=${pkg.groupId != null}")
                }

                PlayerUtils.playNotificationSound()
                val callbacks = DataManager.getCallbacks()
                callbacks?.receiveRealSOS(pkg, sosPackage.location)
                if (callbacks != null) {
                    StardustLog.i(LogType.SOS, SOS_LOG_TAG, "handleRealSOS forwarded to host (receiveRealSOS)")
                } else {
                    StardustLog.e(SOS_LOG_TAG, "handleRealSOS NOT forwarded: no host callbacks; the host never hears of this SOS")
                }
            } catch (e: Exception) {
                StardustLog.e(SOS_LOG_TAG, "handleRealSOS DROPPED: exception while handling SOS", e)
                StardustLog.e("StardustPackageHandler", "Failed to save real SOS message", e)
            }
        }
    }

    private fun handleAddressesReceived(mPackage: StardustPackage) {
        StardustAddressesParser().parseAddresses(mPackage)?.let { addressesPackage ->
            registerDevice(addressesPackage.stardustID)
            updateDeviceSmartphoneAddress()
        }
    }

    /**
     * Re-sends UPDATE_ADDRESS after the registered user's AppId changed, so the connected radio
     * routes to the new ID without waiting for the next handshake. Called only while a link is up.
     * Sends on [handlerScope], off the caller's thread.
     */
    internal fun onRegisteredAppIdChanged() {
        handlerScope.launch { updateDeviceSmartphoneAddress() }
    }

    private fun registerDevice(deviceId: String) {
        val deviceName = SharedPreferencesUtil.getBittelDeviceName()

        //Temp
        if (BleManager.isBluetoothConnected() || BleManager.isUsbEnabled()) {
            deviceName.let { name ->
                // Read and write in one step: a logout or App ID change in between must not be undone.
                var previousDeviceId: String? = null
                SharedPreferencesUtil.updateAppUser { user ->
                    previousDeviceId = user.deviceId
                    RegisterUser(
                        displayName = user.displayName,
                        _deviceId = deviceId,
                        _appId = user.appId,
                    )
                }?.let { RegisteredUserUtils.checkRadioHolder(deviceId, previousDeviceId) }
            }
        }
    }

    /**
     * Sends UPDATE_ADDRESS packet to device with this app's ID and device type.
     * Packet structure: [appId_4bytes][padding_4bytes][device_type_1byte]
     */
    private fun updateDeviceSmartphoneAddress() {
        // No link, no radio to tell — the next handshake sends UPDATE_ADDRESS on connect.
        if (!DataManager.isLinkUp()) return
        val user = RegisteredUserUtils.currentUserFlow.value
        val appId = user?.appId
        if (appId.isNullOrBlank()) {
            StardustLog.w(LogType.CONFIG, "UpdateAddress", "Cannot send UPDATE_ADDRESS: appId not registered")
            return
        }
        // Always the registered user's radio, never an ID taken from elsewhere.
        val destination = user.deviceId
        if (destination.isNullOrBlank()) {
            StardustLog.w(LogType.CONFIG, "UpdateAddress", "Cannot send UPDATE_ADDRESS: registered user has no device ID")
            return
        }

        val clientConnection = DataManager.getClientConnection()

        try {
            val payload = buildUpdateAddressPayload(appId)
            val mPackage = StardustPackageUtils.getStardustPackage(
                source = appId,
                destination = destination,
                stardustOpCode = StardustPackageUtils.StardustOpCode.UPDATE_ADDRESS,
                data = payload
            )
            clientConnection.addMessageToQueue(mPackage)
            StardustLog.d(LogType.CONFIG, "UpdateAddress", "Sent UPDATE_ADDRESS")
        } catch (e: Exception) {
            StardustLog.e("UpdateAddress", "Failed to send UPDATE_ADDRESS packet", e)
        }
    }

    /**
     * Builds UPDATE_ADDRESS payload: appId (4 bytes) + padding (4 bytes) + device type (1 byte).
     */
    private fun buildUpdateAddressPayload(appId: String): Array<Int> {
        return arrayListOf<Int>().apply {
            addAll(StardustPackageUtils.hexStringToByteArray(appId))
            // 4-byte padding (reserved for future use)
            repeat(4) { add(0) }
            // Device type indicator (smartphone)
            add(StardustPackageUtils.BittelAddressUpdate.SMARTPHONE.id)
        }.toIntArray().toTypedArray()
    }

    private fun handleLocationReceived(mPackage: StardustPackage) {
        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage) ?: return
        handlerScope.launch {
            if(mPackage.stardustControlByte.stardustAcknowledgeType == StardustControlByte.StardustAcknowledgeType.DEMAND_ACK) {
                handleAck(
                    source = mPackage.getSourceAsString(),
                    destination = mPackage.getDestAsString(),
                    deliveryType = mPackage.stardustControlByte.stardustDeliveryType
                )
            }

            val locationPackage = StardustLocationParser().parseLocation(mPackage) ?: return@launch

            LocationUtils.saveLocationMessage(
                mPackage.chatId, pkg, locationPackage, MessageState.RECEIVED,
                locationRequested = pkg.requireAck,
            )
            val pollingUtils = DataManager.getPollingUtils()
            if(pollingUtils.isRunning) { pollingUtils.handleResponse(mPackage) }

            PlayerUtils.playNotificationSound()

            DataManager.getCallbacks()?.receiveLocation(
                stardustAPIPackage = pkg,
                location = locationPackage.location)
        }
    }

    private fun handleLocationRequested(mPackage: StardustPackage, randomID: String) {

        StardustLog.d(LogType.LOCATION, TAG) { "LocationRequest $randomID start" }
        // Mapped here, before responding: respondToRequestedLocation swaps this package's source
        // and destination in place. Stamped now so the request sorts ahead of the location that
        // answers it, whichever row reaches the database first.
        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage)
        val receivedAt = System.currentTimeMillis()
        if (pkg != null) {
            handlerScope.launch {
                // Recorded as a plain incoming text, mirroring the "Location Request" row the
                // sender saves in DataManager.requestLocation. Failing costs the row, never the answer.
                try {
                    DataManager.getAppRepo().saveMessage(
                        pkg = pkg,
                        extraData = MessageExtraData.Text(text = DataManager.LOCATION_REQUEST_TEXT),
                        state = MessageState.RECEIVED,
                        type = MessageType.LOCATION_REQUEST,
                        epochTimeMs = receivedAt,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    StardustLog.e(TAG, "Location request could not be saved; answering it anyway", e)
                }
            }
        }

        // Checked after the save, not before: an unlicensed device still records that it was
        // asked, it only does not answer.
        if(ConfigurationUtils.licensedFunctionalities[FunctionalityType.LOCATION] != LimitationType.ENABLED) return

        DataManager.getClientConnection().let {
            LocationUtils.respondToRequestedLocation(
                mPackage = mPackage,
                clientConnection = it,
                isHR = mPackage.stardustControlByte.stardustDeliveryType,
                randomID = randomID)
        }
    }

    private fun handlePTTAI(mPackage: StardustPackage) {
        mPackage.adoptBatchIds(PacketIdBatches.Kind.PTT, PTT_TRANSMISSION_GAP_MS)
        if (PttPipelineFeatureFlag.isEnabled(DataManager.appContext)) {
            PttV2Wiring.init(DataManager.appContext)
            PttV2Wiring.router.onPackage(mPackage, StardustPackageUtils.StardustOpCode.SEND_PTT_AI.codeID)
        } else {
            PlayerUtils.onPTTAiReceived(dataPackage = mPackage)
        }
    }

    private fun handlePTT(mPackage: StardustPackage) {
        // One lookup per transmission, shared by its audio packets — see PTT_TRANSMISSION_GAP_MS.
        mPackage.adoptBatchIds(PacketIdBatches.Kind.PTT, PTT_TRANSMISSION_GAP_MS)
        // v2 receive path (flag-guarded). Semantic codec is CODEC2 here even for SPEECH SEND_MESSAGE.
        if (PttPipelineFeatureFlag.isEnabled(DataManager.appContext)) {
            PttV2Wiring.init(DataManager.appContext)
            PttV2Wiring.router.onPackage(mPackage, StardustPackageUtils.StardustOpCode.SEND_PTT.codeID)
        } else {
            PlayerUtils.onPTTCodecReceived(dataPackage = mPackage)
        }
    }

    private fun handleText(mPackage: StardustPackage) {
        val isSos = mPackage.data?.startsWith(arrayOf(83,79,83)) == true
        // The parts of one long text resolve sender / chat once and share it — the same window
        // the assembler uses to decide that two parts belong to one message. An SOS is a single
        // packet and keeps its own lookup.
        if (!isSos) {
            val carrier = CarriersUtils.getCarrierByControl(mPackage.stardustControlByte.stardustDeliveryType)
            mPackage.adoptBatchIds(PacketIdBatches.Kind.TEXT, TextPartPacing.continuationWindowMs(carrier))
        }
        val pkg = StardustPackageApiMapper.toStardustAPIPackage(mPackage) ?: return
        if(isSos) {
            handleSOS(mPackage)
        } else {
            if(mPackage.stardustControlByte.stardustAcknowledgeType == StardustControlByte.StardustAcknowledgeType.DEMAND_ACK) {
                handlerScope.launch {
                    handleAck(
                        source = mPackage.getSourceAsString(),
                        destination = mPackage.getDestAsString(),
                        deliveryType = mPackage.stardustControlByte.stardustDeliveryType
                    )
                }
            }
            // Queued here, on the receive thread, rather than from a coroutine: the parts of a
            // long text must reach the assembler in the order they arrived.
            textAssembler.onPart(
                key = IncomingTextAssembler.Key(
                    senderId = mPackage.senderId,
                    chatId = mPackage.chatId,
                    groupId = mPackage.groupId,
                    deliveryType = mPackage.stardustControlByte.stardustDeliveryType.value,
                ),
                pkg = pkg,
                text = getCharValue(mPackage.getDataAsString()),
                isLast = pkg.isLast,
            )
            // LAST ends the message, so the next text from this sender looks up afresh.
            if (pkg.isLast) {
                PacketIdBatches.shared.end(
                    mPackage.getSourceAsString(), mPackage.getDestAsString(), PacketIdBatches.Kind.TEXT,
                )
            }
        }
    }

    private fun handleAck(
        source: String,
        destination: String,
        deliveryType: StardustControlByte.StardustDeliveryType
    ) {
        if(ConfigurationUtils.licensedFunctionalities[FunctionalityType.ACK] != LimitationType.ENABLED ||
            ConfigurationUtils.licensedFunctionalities[FunctionalityType.LOCATION] != LimitationType.ENABLED) return

        try {
            val dataPackage = StardustPackageUtils.getStardustPackage(
                source = source,
                destination = destination,
                stardustOpCode = StardustPackageUtils.StardustOpCode.SEND_DATA_RESPONSE,
                data = arrayOf(StardustPackageUtils.Ack, 0x00)
            )
            dataPackage.stardustControlByte.stardustAcknowledgeType = StardustControlByte.StardustAcknowledgeType.NO_DEMAND_ACK
            dataPackage.stardustControlByte.stardustDeliveryType = deliveryType

            DataManager.getClientConnection().let {
                LocationUtils.respondToRequestedLocation(
                    mPackage = dataPackage,
                    clientConnection = it,
                    opCode = StardustPackageUtils.StardustOpCode.SEND_DATA_RESPONSE,
                    isHR = deliveryType)
            }
        } catch (e: Exception) {
            StardustLog.e("StardustPackageHandler", "Failed to handle ACK", e)
        }
    }

    private fun handleDeviceLog (mPackage: StardustPackage) {
        StardustLogParser().parseLog(mPackage)?.let {
            LogUtils.appendToList(it)
        }
    }

    fun Array<Int>.startsWith(subArray: Array<Int>): Boolean {
        if (this.size < subArray.size) return false

        for (i in subArray.indices) {
            if (this[i] != subArray[i]) return false
        }

        return true
    }

    fun Array<Int>.matchesSignatureAt(pos: Int, sig: List<Int>): Boolean {
        if (this.size < pos + sig.size) return false
        return sig.indices.all { i -> this[pos + i] == sig[i] }
    }

    private companion object {
        /**
         * Silence after which the next audio packet from the same sender is a NEW transmission,
         * for sharing the sender / chat lookup ([PacketIdBatches]). A transmission's packets arrive
         * well inside it; a new press after letting go takes longer. Incoming PTT has no per-
         * transmission end event to use instead (RX success/fail fire per packet). A choice, not a
         * radio constant.
         */
        const val PTT_TRANSMISSION_GAP_MS = 2_000L
    }
}
