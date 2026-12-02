package com.commcrete.stardust

import android.bluetooth.le.ScanResult
import android.content.Context
import android.location.Location
import androidx.lifecycle.MutableLiveData
import com.commcrete.stardust.enums.ConnectionType
import com.commcrete.stardust.enums.ScanFailure
import com.commcrete.stardust.stardust.StardustInitConnectionHandler
import com.commcrete.stardust.stardust.model.SOSPackage
import com.commcrete.stardust.stardust.model.StardustAppEventPackage
import com.commcrete.stardust.stardust.model.config.CurrentPreset
import com.commcrete.stardust.stardust.model.config.PresetSwitchRequest
import com.commcrete.stardust.enums.FunctionalityType
import com.commcrete.stardust.transport.ConnectionState
import com.commcrete.stardust.transport.DiscoveredDevice
import com.commcrete.stardust.transport.PairedDevice
import com.commcrete.stardust.transport.PairingState
import com.commcrete.stardust.transport.ScanState
import com.commcrete.stardust.util.Carrier
import com.commcrete.stardust.util.FileReceiver
import com.commcrete.stardust.util.FileSender
import com.commcrete.stardust.util.FileUtils.FileTransferData
import com.commcrete.stardust.util.OwnSosSender
import com.commcrete.stardust.util.SOSUtils
import com.commcrete.stardust.util.audio.RecorderUtils
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * A Stardust/Bittel device already bonded to the phone (paired from phone Settings or another
 * app) that the app can adopt. [address] is the BLE MAC; [name] is a display label.
 */
data class AdoptableDevice(val address: String, val name: String)

/**
 * Why a BLE connection couldn't be established/continued, so the host can show the user an
 * actionable message (enable Bluetooth, grant a permission, etc.) instead of a generic failure.
 */
enum class BleUnavailableReason {
    /** The Bluetooth adapter is turned off. */
    BLUETOOTH_DISABLED,
    /** The device has no Bluetooth adapter / BLE hardware. */
    BLUETOOTH_UNSUPPORTED,
    /** `BLUETOOTH_CONNECT` runtime permission (Android 12+) is not granted. */
    CONNECT_PERMISSION_MISSING,
    /** `BLUETOOTH_SCAN` runtime permission (Android 12+) is not granted. */
    SCAN_PERMISSION_MISSING,
    /** Cause could not be determined. */
    UNKNOWN,
}

/**
 * Where an outgoing PTT recording is in its lifecycle. Reported through
 * [StardustAPICallbacks.onPttRecordingStateChanged].
 *
 * The normal sequence is [STARTED] → [STOPPED] → [SENT]. They are distinct moments, not synonyms: the
 * microphone is released at key-up ([STOPPED]) while encoding and transmission continue for some time
 * afterwards ([SENT]). [ERROR] is terminal and replaces whatever would have followed — a recording that
 * errors never reports [SENT].
 *
 * Each state is reported at most once per recording.
 */
enum class PttRecordingState {
    /** The microphone is open and capturing. Not merely "startPTT was called". */
    STARTED,
    /** Key-up: the microphone has been released. Encoding and transmission are still in progress. */
    STOPPED,
    /** Every packet of this recording has been handed to the radio link. Terminal. */
    SENT,
    /** The recording failed and produced nothing further — see [PttRecordingEvent.error]. Terminal. */
    ERROR,
}

/** Why a PTT recording failed. Accompanies [PttRecordingState.ERROR]. */
enum class PttRecordingError {
    /** A recording was already in progress, so this key-down was ignored. */
    ALREADY_RECORDING,
    /** The microphone could not be opened — typically another app or a call holds it. */
    MIC_UNAVAILABLE,
    /** The encoder was unavailable (e.g. the AI models are not loaded in this process). */
    ENCODER_UNAVAILABLE,
    /** Anything else: the capture/encode/transmit pipeline failed or was cancelled. */
    UNKNOWN,

    // The three below: the microphone opened, but Android delivered silence instead of audio
    // (AudioRecordingConfiguration.isClientSilenced, API 29+). Reported at open, or mid-recording when the
    // mute arrives later — then after STARTED/STOPPED, and the audio captured before the mute is still sent.
    // Below API 29 a mute cannot be detected and the recording goes out silent.

    /**
     * Android muted the microphone because the app was not on screen and has no microphone foreground
     * service — on a phone that locks, a few seconds after the screen goes off.
     */
    MIC_MUTED_IN_BACKGROUND,
    /** A phone or VoIP call holds the microphone. Available again when the call ends. */
    MIC_TAKEN_BY_CALL,
    /**
     * Muted while on screen and not in a call: the system "Microphone access" toggle is off, or another
     * app has capture priority. Android does not let an app tell those two apart.
     */
    MIC_ACCESS_BLOCKED,
}

/**
 * One lifecycle event of one outgoing PTT recording.
 *
 * [recordingId] is minted by the SDK at key-down and is unique per recording (including for a key-down
 * rejected with [PttRecordingError.ALREADY_RECORDING], which gets its own id). Use it to correlate the
 * events of a single recording — a [SENT][PttRecordingState.SENT] can arrive after the NEXT recording has
 * already started, so matching on [receiverId] alone is not sufficient.
 *
 * [chatId], [receiverId] and [codeType] echo the values passed to [StardustAPI.startPTT].
 */
data class PttRecordingEvent(
    val recordingId: String,
    val state: PttRecordingState,
    val chatId: String,
    val receiverId: String,
    val codeType: RecorderUtils.CODE_TYPE?,
    /** Set only when [state] is [PttRecordingState.ERROR]. */
    val error: PttRecordingError? = null,
)

interface StardustAPI {

    // Send to the SDK
    fun sendMessage(chatId: String, stardustAPIPackage: StardustAPIPackage, text : String)
    fun startPTT(chatId: String, stardustAPIPackage: StardustAPIPackage, codeType: RecorderUtils.CODE_TYPE): File?
    /**
     * Where the hardware PTT button (J-box CTS) talks when pressed. Call it when a chat opens; each
     * [startPTT] also updates it. The sender is always the registered user.
     */
    fun setPttTarget(chatId: String, destination: String)
    /** [file] is whatever [startPTT] returned — null on the v2 pipeline, which still needs this call. */
    fun stopPTT(chatId: String, stardustAPIPackage: StardustAPIPackage, codeType: RecorderUtils.CODE_TYPE, file: File?)

    /**
     * Set the playback level of ONE incoming PTT stream, independently of every other stream.
     *
     * [streamId] identifies the stream and is built from the receive callbacks' package, as delivered by
     * [StardustAPICallbacks.startedReceivingPTT] / [StardustAPICallbacks.receivePTT]:
     * `"${groupId}_${senderId}"` when `groupId` is non-null, otherwise `senderId`. A group PTT is one
     * stream per TALKER in that group, so each talker's level is independent.
     *
     * [level] is a linear amplitude: `0f` silence, `1f` unity. Above `1f` it is a boost, applied with a
     * LoudnessEnhancer as `2000·log10(level)` mB on top of the stream's own processing — `2f` is about
     * +6 dB. The SDK sets no ceiling: how loud is the host's decision. Any level greater than 0 also
     * un-mutes the stream.
     *
     * Applies immediately to a live stream and is remembered for a stream that has not started yet, so it
     * is safe to call before the first packet arrives. The value persists after the stream ends, so the
     * next PTT from the same peer/group reuses it. There is no getter — keep the level in the app if the
     * UI needs to display it. No-op while the SDK is on the legacy PTT pipeline.
     */
    fun setPttVolume(streamId: String, level: Float)

    /**
     * Mute or un-mute ONE incoming PTT stream without losing its chosen level: un-muting restores the
     * level previously set via [setPttVolume] rather than snapping to unity. See [setPttVolume] for where
     * [streamId] comes from. No-op while the SDK is on the legacy PTT pipeline.
     */
    fun setPttMuted(streamId: String, muted: Boolean)
    fun sendLocation(chatId: String, stardustAPIPackage: StardustAPIPackage, location: Location)
    fun sendImage(data: FileTransferData.Send, onFileStatusChange: FileSender.OnFileStatusChange): Deferred<Boolean>
    fun sendFile(data: FileTransferData.Send, onFileStatusChange: FileSender.OnFileStatusChange): Deferred<Boolean>
    fun stopSendFile(data: FileTransferData.Send)
    fun requestLocation(stardustAPIPackage: StardustAPIPackage)
    fun sendSOS(stardustAPIPackage: StardustAPIPackage, location: Location, type: SOSUtils.SOS_REPORT_TYPES?)
    fun init(appContext: Context, pluginContext: Context, fileLocation : String)

    /**
     * The one connection read-model: link + handshake state combined. Collect this instead of
     * [StardustAPICallbacks.connectionStatusChanged] and [StardustAPICallbacks.onDeviceInitialized].
     *
     * It is a `StateFlow`, so a new collector immediately receives the current value and repeated
     * identical states emit once. Use `state.transport` for which link is carrying the radio and
     * `state.isUsable` for "can I talk to the device".
     */
    fun connectionState(): StateFlow<ConnectionState>

    /**
     * Starts discovery and returns the one stream a pairing screen needs: the device list (already-
     * bonded radios included from the first emission), whether a scan is running, and why it
     * couldn't run. Replaces [scanForDevice] + [StardustAPICallbacks.onScanFailure] +
     * [StardustAPICallbacks.onAdoptableDevicesFound].
     *
     * Call it again to rescan — the SDK's scan window closes on its own and the stream then reports
     * [ScanState.Stopped].
     */
    fun scanForDevices(): StateFlow<ScanState>

    /** Stops discovery. The stream stays valid and reports [ScanState.Stopped]. */
    fun stopScan()

    /**
     * Connects to a discovered radio by [DiscoveredDevice.address] and runs the init handshake —
     * bonding first when the radio isn't bonded yet, adopting the existing bond when it is. One
     * entry point for both, replacing [connectToDevice] and [adoptDevice].
     *
     * Returns [pairingState]: drive the pairing dialog from it until [PairingState.Paired] or
     * [PairingState.Failed], then follow [connectionState] for the handshake.
     */
    fun connect(address: String): StateFlow<PairingState>

    /**
     * Progress of the most recent pairing attempt (from [connect] or a companion-device association).
     * A `StateFlow`: a new collector immediately gets the current value.
     */
    fun pairingState(): StateFlow<PairingState>

    /**
     * Cancels a pairing that is still Connecting / AwaitingConfirmation; the stream returns to
     * [PairingState.Idle]. Returns false when nothing was in flight — once Paired, use
     * [disconnectFromDevice] instead.
     */
    fun cancelPairing(): Boolean

    /**
     * The radio this app is paired with (address + display name), or null when none. Emits again
     * when the name is resolved after pairing, so show `name ?: <your fallback>` and let it update.
     */
    fun pairedDevice(): StateFlow<PairedDevice?>

    @Deprecated(
        "Collect scanForDevices() instead: it reports failures and already-bonded radios on the " +
            "same stream, and does not expose the framework ScanResult type.",
        ReplaceWith("scanForDevices()")
    )
    fun scanForDevice(): MutableLiveData<List<ScanResult>>

    @Deprecated(
        "Use connect(address), which also covers already-bonded radios.",
        ReplaceWith("connect(device.device.address)")
    )
    fun connectToDevice(device: ScanResult)
    fun disconnectFromDevice(disconnectByForce: Boolean)
    fun logout()
    fun setCallback(stardustAPICallbacks: StardustAPICallbacks)
    /**
     * The active preset's RDs, RD4 left out, or null before the radio's first configuration. A
     * plain read: safe from any thread, changes nothing, and safe to call from an observer of the
     * RD list.
     */
    fun getCarriers (): List<Carrier>?

    /**
     * [getCarriers] as a stream: the current list on collection, then each new one — a new
     * configuration, a preset switch, an RD selection change, or a disconnect (empty). Empty, not
     * silent, before the first configuration.
     *
     * May repeat an unchanged list, and an RD selection change arrives as a list equal to the last
     * one (the RDs are edited in place), so never drop "equal" lists. Conflated: a burst may skip
     * to its last list. Values arrive in the collector's context; collecting registers an observer
     * on the main thread, removed when collection ends.
     */
    fun observeCarriers(): Flow<List<Carrier>>

    /**
     * How long [carrier] may stay silent mid-transmission or mid-reception before a TX or RX indicator
     * gives up: the measured airtime of a 200-byte package at the carrier's last reported bandwidth
     * (the same for every [functionality] today). [carrier] is a radio event's, numbered by F.
     */
    fun getChannelTimeoutMs(carrier: Carrier, functionality: FunctionalityType): Long

    /**
     * Whether [codeType] can record and play in this process. False after the plugin was reinstalled
     * into a running ATAK and the codec's native library stayed with the old copy — until ATAK
     * restarts. The first call may touch a lock file or load a native library: call it off the main thread.
     */
    fun isCodecAvailable(codeType: RecorderUtils.CODE_TYPE): Boolean
    /**
     * Starts this user's SOS from [location]. Retried until the radio accepts it — through no link,
     * no Device ID yet, a lost write or reply — and never re-sent after. Follow [ownSosState]: only
     * [OwnSosSender.State.Sent] means it went out. False when one is already under way.
     */
    fun sendRealSOS(location: Location): Boolean

    /** This user's own SOS, from the trigger until the radio reports transmitting it. */
    fun ownSosState(): StateFlow<OwnSosSender.State>

    /**
     * Stops this user's SOS. True when nothing was ever written to the radio, so there is nothing
     * to cancel on it; false when the radio may hold it and the host must send the cancel
     * ([AckSOS] from this user to the local radio).
     */
    fun cancelOwnSos(): Boolean

    /**
     * Sends a refused SOS ([OwnSosSender.State.Refused], the radio's Nack) again, from the same
     * location. False when there is none.
     */
    fun retryOwnSos(): Boolean
    fun AckSOS(stardustAPIPackage: StardustAPIPackage)
    fun setSecurityKey(key: String, name : String)
    fun setSecurityKeyDefault()
    fun getSecurityKey(): ByteArray
    fun reconnectToCurrentDevice()
    fun canRecord(): MutableLiveData<Boolean>

    /**
     * Asks the radio to switch to [preset]. Only enqueues, on the caller's thread; the result says
     * whether anything was sent — see [PresetSwitchRequest].
     */
    fun switchToPreset(preset: CurrentPreset): PresetSwitchRequest

    /**
     * Stardust devices already bonded to the phone that are not the app's current device.
     * Empty if Bluetooth is off or CONNECT permission is missing.
     */
    @Deprecated(
        "scanForDevices() already lists these, flagged with DiscoveredDevice.alreadyBonded.",
        ReplaceWith("scanForDevices()")
    )
    fun getAdoptableDevices(): List<AdoptableDevice>

    /**
     * Adopts an already-bonded device by its MAC [address]: persists it, marks it paired, and
     * connects + syncs to fetch its data. Returns false if the address is not a bonded Stardust
     * device.
     */
    @Deprecated(
        "Use connect(address), which bonds or adopts as appropriate.",
        ReplaceWith("connect(address)")
    )
    fun adoptDevice(address: String): Boolean
}

// Receive from the SDK
interface StardustAPICallbacks {
    fun pttMaxTimeoutReached ()

    /**
     * One outgoing PTT recording changed state — started, stopped, fully sent, or failed. Replaces the
     * separate started/stopped callbacks so every stage carries the same payload
     * ([PttRecordingEvent]: recording id, chat, receiver, codec, and the error when there is one).
     *
     * Called on whichever SDK thread reached that moment — the capture thread for
     * [PttRecordingState.STARTED] / [PttRecordingState.STOPPED], a background thread for
     * [PttRecordingState.SENT] — so hop to the main thread before touching UI. Exceptions thrown here are
     * caught and logged by the SDK; on the capture path an escaping exception would otherwise kill the
     * very recording being announced.
     */
    fun onPttRecordingStateChanged(event: PttRecordingEvent)
    fun receiveMessage(stardustAPIPackage: StardustAPIPackage, text : String)
    fun receiveLocation(stardustAPIPackage: StardustAPIPackage, location: Location)
    fun receiveSOS(stardustAPIPackage: StardustAPIPackage, sosPackage: SOSPackage)
    fun receiveRealSOS(stardustAPIPackage: StardustAPIPackage, location: Location)
    fun handleSOSAck(stardustAPIPackage: StardustAPIPackage)

    /**
     * The local radio's SOS send process ended (SEND_SOS_INTERRUPT 0xF9 `[0,…]`): after its last
     * round, or cancelled on the radio — the payload does not say which. Not an acknowledgement;
     * an ack by someone arrives through [handleSOSAck].
     */
    fun onOwnSosEnded() {}
    fun receivePTT(stardustAPIPackage: StardustAPIPackage, byteArray : ByteArray)
    fun startedReceivingPTT(stardustAPIPackage: StardustAPIPackage, file: File)
    fun stopReceivingPTT(stardustAPIPackage: StardustAPIPackage)
    /**
     * An incoming image transfer completed and [file] is saved. Its RECEIVED row is written
     * concurrently and may not exist yet. Called on the main thread.
     */
    fun receiveImage(data: FileTransferData.Receive, file: File)

    /**
     * An incoming file or contact transfer completed and [file] is saved. Its RECEIVED row is
     * written concurrently and may not exist yet. Called on the main thread.
     */
    fun receiveFile(data: FileTransferData.Receive, file: File)

    /**
     * Progress of an incoming transfer, by [FileTransferData.Receive.id]. Called on the main
     * thread. A V2 transfer whose header and every copy were lost reports none: it shows up
     * first through [receiveFile] / [receiveImage].
     */
    fun receiveFileStatus(
        data: FileTransferData.Receive,
        percentage: Int,
    )
    /**
     * An incoming file/image transfer did not deliver its file — packages were lost
     * ([FileReceiver.FileFailure.MISSING]), this side could not save it
     * ([FileReceiver.FileFailure.ERROR]), or the radio went away mid-transfer
     * ([FileReceiver.FileFailure.DISCONNECTED]).
     *
     * A FAILED attachment message carrying the reason has already been written to the
     * conversation by the time this is called, so re-reading the thread here is safe.
     * The row has no file path — a failed transfer writes nothing to disk. The app owns
     * the wording shown for each reason.
     *
     * Not always final for MISSING and DISCONNECTED: if packages resume within
     * `FileReceiver.LATE_WINDOW_MS`, the transfer either completes (receiveFile /
     * receiveImage) or reopens — the row returns to RECEIVING and [receiveFileStatus]
     * resumes for the same [FileTransferData.Receive.id].
     *
     * Called on the main thread. The outgoing counterpart is
     * [com.commcrete.stardust.util.FileSender.OnFileStatusChange.failedSending].
     */
    fun receiveFailure(
        data: FileTransferData.Receive,
        failure: FileReceiver.FileFailure
    )

    /**
     * Sees every outgoing file/image send, app-wide: each send's events reach this observer right
     * after the listener the send was started with, on the same thread — so anything that did not
     * start a send (a debug test log) can still follow it. Read again on every event. Null: none.
     */
    val fileSendObserver: FileSender.OnFileStatusChange? get() = null

    @Deprecated(
        "Collect StardustAPI.connectionState() and read `state.transport` — one source instead of two.",
        ReplaceWith("")
    )
    fun connectionStatusChanged(connectionType: ConnectionType?) {}
    fun onDeviceConnectionRSSIChanged (rssi : Int)
    fun onSignalRSSIChanged(rssiData: StardustAppEventPackage.RSSIPackage) // called with snr = null if no refresh arrives within 15s (see AppEvents.updateRssiSignalChanged)
    fun onBatteryChanged(battery : Int)
    fun onAppEvent(stardustAppEventPackage: StardustAppEventPackage)
    /**
     * Called when a BLE connection can't be established or is dropped for a determinable reason
     * ([BleUnavailableReason]) — permission missing, Bluetooth off, unsupported, etc.
     * [deviceName] is the target device's name/MAC if known.
     */
    @Deprecated(
        "Collect StardustAPI.connectionState() and handle ConnectionState.Blocked(reason).",
        ReplaceWith("")
    )
    fun onConnectionUnavailable(reason: BleUnavailableReason, deviceName: String?) {}

    /**
     * A BLE scan could not start, or the platform rejected it.  See [ScanFailure] for what each
     * value means and what the user has to change.
     */
    @Deprecated(
        "Collect StardustAPI.scanForDevices() and handle ScanState.Failed(reason).",
        ReplaceWith("")
    )
    fun onScanFailure(failure: ScanFailure) {}

    /**
     * The SDK's internal handshake state. Exposed before [ConnectionState] existed; it leaks an
     * internal enum whose values the host has to interpret.
     */
    @Deprecated(
        "Collect StardustAPI.connectionState(): Syncing / Ready / Error / Blocked cover every value.",
        ReplaceWith("")
    )
    fun onDeviceInitialized(state: StardustInitConnectionHandler.State) {}

    /**
     * Called when the app is not paired but finds Stardust devices already bonded to the phone
     * (paired from phone Settings or another app).
     */
    @Deprecated(
        "scanForDevices() lists these alongside scanned radios, flagged alreadyBonded.",
        ReplaceWith("")
    )
    fun onAdoptableDevicesFound(devices: List<AdoptableDevice>) {}
}