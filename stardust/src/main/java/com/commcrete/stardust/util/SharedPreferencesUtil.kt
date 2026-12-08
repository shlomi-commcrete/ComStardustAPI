package com.commcrete.stardust.util


import android.content.Context.MODE_PRIVATE
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.preference.PreferenceManager
import com.google.android.gms.location.LocationRequest
import com.commcrete.stardust.R
import com.commcrete.stardust.request_objects.RegisterUser
import com.commcrete.stardust.request_objects.User
import com.commcrete.stardust.ble.BleManager
import com.commcrete.stardust.transport.LinkWakeLock
import com.commcrete.stardust.usb.BittelUsbManager2
import com.commcrete.stardust.util.connectivity.PortUtils
import com.commcrete.stardust.request_objects.model.license.License
import com.commcrete.stardust.request_objects.takeHistoryFrom
import com.commcrete.stardust.request_objects.toJson
import com.commcrete.stardust.stardust.model.config.Preset
import com.commcrete.stardust.stardust.model.config.SnifferMode
import com.commcrete.stardust.transport.PairedDeviceTracker
import com.commcrete.stardust.util.audio.RecorderUtils
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.commcrete.stardust.ai.codec.WavTokenizerDecoder
import kotlin.collections.get
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

object SharedPreferencesUtil {
    private const val PACKAGE_NAME = "com.commcrete.bittell"
    private const val KEY_USER_ID = "user_info"
    private const val KEY_USER_OBJ = "user_obj"
    private const val KEY_INITIAL_DEVICE_ID = "initial_device_id"
    private const val KEY_CONNECTED_TO_UNKNOWN_DEVICE = "connected_to_unknown_device"
    private const val KEY_BEETLE_DEVICE = "bittel_device"
    private const val KEY_BEETLE_DEVICE_NAME = "bittel_device_name"
    private const val KEY_PHONE_NUMBER = "phone_number"
    private const val KEY_PASSWORD = "password"
    private const val KEY_ESP_PORT = "esp_port"
    private const val KEY_FIREBASE_TOKEN = "firebase_token"
    private const val KEY_LICENSES = "licenses"
    private const val KEY_DEVELOPER = "is_developer"
    private const val KEY_APP_USER = "app_user"

    //Preferences
    private const val KEY_CODEC_HANDLE_GAIN = "handle_gain"
    private const val KEY_AUDIO_GAIN = "handle_ai_gain"
    private const val KEY_ENABLE_AUTO_GAIN_CONTROL = "enable_auto_gain_control"
    private const val KEY_ENABLE_NOISE_SUPPRESSOR = "enable_noise_suppressor"
    private const val KEY_ENABLE_ACOUSTIC_ECHO_CONTROL = "enable_acoustic_echo_control"
    private const val KEY_CODEC_RECORDING_TYPE = "recording_type"
    private const val KEY_AI_RECORDING_TYPE = "ai_recording_type"
    private const val KEY_BITTEL_BIT_SERVER = "enable_bittel_server"
    private const val KEY_ENABLE_PTT_SOUND = "enable_ptt_sound"
    private const val KEY_SELECT_CONNECTIVITY_OPTIONS = "select_connectivity_options"
    private const val KEY_BITTEL_ACK = "enable_bittel_ack"
    private const val KEY_PTT_TIMEOUT = "ptt_timeout"
    private const val KEY_SAVE_PTT_FILES = "save_ptt_files"
    private const val KEY_EXPORT_SESSION_DATA_ON_LOGOUT = "export_session_data_on_logout"

    //Record type Values

    val AUDIO_SOURCE_TO_KEY = mapOf(
        //MediaRecorder.AudioSource.DEFAULT to "Default",
        MediaRecorder.AudioSource.MIC to "Mic",
        //MediaRecorder.AudioSource.VOICE_CALL to "Voice Call",
        //MediaRecorder.AudioSource.CAMCORDER to "Camcorder",
        //MediaRecorder.AudioSource.VOICE_COMMUNICATION to "Voice Communication",
        //MediaRecorder.AudioSource.VOICE_RECOGNITION to "Voice Recognition"
    )

    private val KEY_TO_AUDIO_SOURCE = AUDIO_SOURCE_TO_KEY.entries
        .associate { (k, v) -> v to k }

    //Location type Values
    private const val KEY_LOCATION_PRIORITY = "select_location_priority"
    private const val KEY_LOCATION_ACCURACY = "location_accuracy"
    private const val KEY_LOCATION_INTERVAL = "location_interval"
    private const val KEY_LOCATION_MANUAL = "location_manual"
    private const val KEY_SPLIT_LOCATIONS = "split_locations_in_chat"

    private const val KEY_IS_CONFIG_SAVED = "configSaved"

    //SOS Contacts
    private const val KEY_SOS_SELECTED_1 = "sos_selected_1"
    private const val KEY_SOS_SELECTED_2 = "sos_selected_2"
    private const val KEY_SOS_LAST_DESTINATIONS = "sos_last_destinations"

    private const val KEY_EQ_BAND = "eq_band_"

    private const val KEY_ADMIN_MODE = "admin_mode_type"
    private const val KEY_ADMIN_LOCAL_MODE = "admin_mode_type_name"

    private const val KEY_LAST_USER = "last_user"
    private const val KEY_ALERT_DEST = "alert_dest"

    private const val KEY_RSSI_SOURCE = "rssi_source"

    //Output Values
    private const val KEY_DEFAULT_AUDIO_OUTPUT = "Builtin-Speakers"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_WIRED_HEADPHONES = "Wired-Headphones"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_USB_HEADSET = "USB-Headset"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_EARPIECE = "Earpiece"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_BLUETOOTH = "Bluetooth-Device"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_HDMI = "HDMI"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_BLUETOOTH_A2DP = "Bluetooth-A2DP"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_REMOTE_SUBMIX = "Remote-Submix"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_UNKNOWN = "Default"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_WIRED_HEADSET = "Wired-Headset"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_AUX_LINE = "Aux"
    private const val KEY_DEFAULT_AUDIO_OUTPUT_TYPE_TEL = "Telephony"

    //Input Values
    private const val KEY_DEFAULT_AUDIO_INPUT = "Builtin-Mic"
    private const val KEY_DEFAULT_AUDIO_INPUT_DEFAULT = "Default"
    private const val KEY_DEFAULT_AUDIO_INPUT_WIRED_HEADPHONES = "Wired-Headphones"
    private const val KEY_DEFAULT_AUDIO_INPUT_USB_HEADSET = "USB-Headset"
    private const val KEY_DEFAULT_AUDIO_INPUT_USB_DEVICE = "USB-Device"
    private const val KEY_DEFAULT_AUDIO_INPUT_EARPIECE = "Earpiece"
    private const val KEY_DEFAULT_AUDIO_INPUT_BLUETOOTH = "Bluetooth-Device"

    private const val KEY_OUTPUT_DEFAULT = "output_default"
    private const val KEY_INPUT_DEFAULT = "input_default"
    private const val KEY_INPUT_CODEC = "codec_type"

    //Carriers
    const val KEY_LAST_CARRIERS = "local_carriers"
    private const val KEY_LAST_PRESETS = "local_presets"
    private const val KEY_SOS_DEFAULT = "sos_default"
    private const val KEY_TEXT_DEFAULT = "text_default"
    private const val KEY_LOCATION_DEFAULT = "location_default"
    private const val KEY_PTT_DEFAULT = "ptt_default"
    private const val KEY_BFT_DEFAULT = "bft_default"
    private const val KEY_FILE_DEFAULT = "file_default"
    private const val KEY_IMAGE_DEFAULT = "image_default"

    //Location
    private const val KEY_LOCATION_FORMAT = "location_format"
    private const val KEY_KEY_NAME = "key_name_crypto"
    private const val KEY_ERASE = "key_is_erased"

    //Files
    private const val KEY_RESILIENCE = "key_resilience"
    private const val KEY_FILE_SENDING_PROTOCOL = "key_file_sending_protocol"
    private const val KEY_FILE_COMPRESSION_TYPE = "key_file_compression_type"
    //Audio Ai
    private const val KEY_DEFAULT_AUDIO_DECODE_TYPE = "audio_ai_decode_type"
    private const val KEY_DEFAULT_AUDIO_MODEL_TYPE = "audio_ai_model_type"
    private const val KEY_NOISE_CANCELLATION_ENABLED = "voice_cancellation_enabled"

    private fun getPrefs(): SharedPreferences {
        return DataManager.appContext.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
    }

    // No getPrefsPlugin(): DataManager.pluginContext grants the plugin APK's
    // resources, assets and classloader, not write access to the plugin
    // package's data directory — we run under ATAK's UID. See setIsErased.

    fun getUserID(): String? {
        return getPrefs().getString(KEY_USER_ID, null)
    }

    fun getPhoneNumber(): String? {
        return getPrefs().getString(KEY_PHONE_NUMBER, null)
    }

    fun savePhoneNumber(phoneNumber: String) {
        getPrefs().edit { putString(KEY_PHONE_NUMBER, phoneNumber) }
    }

    fun getPassword(): String? {
        return getPrefs().getString(KEY_PASSWORD, null)
    }

    fun savePassword(password: String) {
        getPrefs().edit { putString(KEY_PASSWORD, password) }
    }

    fun removePassword() : Boolean {
        getPrefs().edit { remove(KEY_PASSWORD) }
        return true
    }

    fun removePhone() : Boolean {
        getPrefs().edit { remove(KEY_PHONE_NUMBER) }
        return true
    }

    fun removeUserID() {
        getPrefs().edit { remove(KEY_USER_ID) }
    }

    fun setUserID(userId : String){
        getPrefs().edit { putString(KEY_USER_ID, userId) }
    }

    // ── Paired radio identity ────────────────────────────────────────────────
    // Two copies: the bittel_device / bittel_device_name preferences (primary) and the
    // bittelMacAddress / bittelName fields of the saved app user (backup). Getters fall back to
    // the backup when the primary is missing. Writes use commit() — the address is what startup
    // reconnects from, and it is often written moments before the user leaves the app.

    /**
     * Saves the paired radio's address. When it differs from the saved one, the old radio's name
     * is cleared so it can't label the new radio — save the new name AFTER calling this.
     */
    fun setBittelDevice(bittelDevice : String) {
        val previous = getBittelDevice()
        val isNewDeviceConnection = previous != bittelDevice
        if (isNewDeviceConnection && !previous.isNullOrBlank()) clearBittelDeviceName()
        if (getPrefs().getString(KEY_BEETLE_DEVICE, null) != bittelDevice) {
            getPrefs().edit(commit = true) { putString(KEY_BEETLE_DEVICE, bittelDevice) }
        }
        updateAppUserBackup { it.bittelMacAddress = bittelDevice }
        // A new radio is now saved twice — at bond time and again at service discovery. Skip the
        // flag on that second save once, so "connected to unknown device" still reads true for
        // the first connection, as when only the service-discovery save existed.
        if (isNewDeviceConnection) {
            newDeviceFlagHeldFor = bittelDevice
            setConnectedToUnknownDevice(true)
        } else if (newDeviceFlagHeldFor == bittelDevice) {
            newDeviceFlagHeldFor = null
        } else {
            setConnectedToUnknownDevice(false)
        }
        PairedDeviceTracker.refresh()
    }

    @Volatile
    private var newDeviceFlagHeldFor: String? = null

    fun removeBittelDevice() : Boolean {
        getPrefs().edit(commit = true) { remove(KEY_BEETLE_DEVICE) }
        updateAppUserBackup { it.bittelMacAddress = null }
        PairedDeviceTracker.refresh()
        return true
    }

    /** Saves the paired radio's display name. Blank names are ignored so a known name is never erased. */
    fun setBittelDeviceName(bittelDeviceName : String){
        if (bittelDeviceName.isBlank()) return
        if (getPrefs().getString(KEY_BEETLE_DEVICE_NAME, null) != bittelDeviceName) {
            getPrefs().edit(commit = true) { putString(KEY_BEETLE_DEVICE_NAME, bittelDeviceName) }
        }
        updateAppUserBackup { it.bittelName = bittelDeviceName }
        PairedDeviceTracker.refresh()
    }

    /** The paired radio's name, from the preference or else the app-user backup; "" if unknown. */
    fun getBittelDeviceName() : String {
        getPrefs().getString(KEY_BEETLE_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }?.let { return it }
        return RegisteredUserUtils.currentUserFlow.value?.bittelName?.takeIf { it.isNotBlank() } ?: ""
    }

    fun removeBittelDeviceName() : Boolean {
        clearBittelDeviceName()
        PairedDeviceTracker.refresh()
        return true
    }

    private fun clearBittelDeviceName() {
        getPrefs().edit(commit = true) { remove(KEY_BEETLE_DEVICE_NAME) }
        updateAppUserBackup { it.bittelName = null }
    }

    /**
     * Applies [change] to the saved app user's backup fields and persists it, only when that
     * actually changes something. Mutates the instance already in RegisteredUserUtils, so the user
     * StateFlow doesn't re-emit for a backup write. Synchronized with [setAppUser] /
     * [removeAppUser] so a backup write can never resurrect a user that logout just removed.
     */
    @Synchronized
    private fun updateAppUserBackup(change: (RegisterUser) -> Unit) {
        val user = RegisteredUserUtils.currentUserFlow.value ?: return
        val before = user.bittelMacAddress to user.bittelName
        change(user)
        if (before == (user.bittelMacAddress to user.bittelName)) return
        getPrefs().edit(commit = true) { putString(KEY_APP_USER, user.toJson()) }
    }

    fun setLicenses(licenses : String){
        getPrefs().edit { putString(KEY_LICENSES, licenses) }
    }

    fun getLicenses() : License?{
        val licensesString = getPrefs().getString(KEY_LICENSES, "")
        return Gson().fromJson(licensesString, License::class.java)
    }

    fun getConnectedToUnknownDevice(): Boolean {
        return getPrefs().getBoolean(KEY_CONNECTED_TO_UNKNOWN_DEVICE, false)
    }

    fun setConnectedToUnknownDevice(isNewConnection: Boolean) {
        return getPrefs().edit { putBoolean(KEY_CONNECTED_TO_UNKNOWN_DEVICE, isNewConnection) }
    }

    fun getUserInitialDeviceID() : String {
        return getPrefs().getString(KEY_INITIAL_DEVICE_ID, "") ?: ""
    }

    fun setUserInitialDeviceID(deviceId: String) {
        return getPrefs().edit { putString(KEY_INITIAL_DEVICE_ID, deviceId) }
    }

    /**
     * The paired radio's address, from the preference or else the app-user backup. Falls back only
     * when the preference is absent/blank — a legacy "empty" marker is returned as-is.
     */
    fun getBittelDevice() : String?{
        val primary = getPrefs().getString(KEY_BEETLE_DEVICE, "")
        if (!primary.isNullOrBlank()) return primary
        return RegisteredUserUtils.currentUserFlow.value?.bittelMacAddress?.takeIf { it.isNotBlank() } ?: primary
    }

    fun setFirebaseToken(token : String){
        getPrefs().edit { putString(KEY_FIREBASE_TOKEN, token) }
    }

    @Synchronized
    fun setAppUser(appUser : RegisterUser) {
        // Callers build a fresh RegisterUser (e.g. on every init address exchange); carry the
        // paired-radio backup over so rebuilding the user never drops it.
        if (appUser.bittelMacAddress.isNullOrBlank()) {
            appUser.bittelMacAddress = getBittelDevice()?.takeIf { it.isNotBlank() }
        }
        if (appUser.bittelName.isNullOrBlank()) {
            appUser.bittelName = getBittelDeviceName().takeIf { it.isNotBlank() }
        }
        // Same reason: the init address exchange rebuilds the user from ids alone.
        if (appUser.iconKey == null) {
            appUser.iconKey = getAppUser()?.iconKey
        }
        // Same again: the link-up writers rebuild the user from ids alone and must never drop the link.
        if (appUser.linkedDeviceId == null) {
            appUser.linkedDeviceId = getAppUser()?.linkedDeviceId
        }
        val previous = RegisteredUserUtils.currentUserFlow.value
        // The own-id history lives only here, so every write keeps it — see takeHistoryFrom.
        appUser.takeHistoryFrom(previous, System.currentTimeMillis())
        if ((appUser.formerIds?.size ?: 0) != (previous?.formerIds?.size ?: 0)) {
            StardustLog.i(LogType.STORAGE, "SharedPreferencesUtil", "Own id replaced; former ids=${appUser.formerIds?.size ?: 0}")
        }
        // The login on the timeline. The handshake's rewrites find the user already there and log nothing.
        val isLogin = previous?.appId.isNullOrBlank() && appUser.appId.isNotBlank()
        if (isLogin) {
            StardustLog.i(LogType.STORAGE, "SharedPreferencesUtil", "User logged in")
        }
        getPrefs().edit { putString(KEY_APP_USER, appUser.toJson()) }
        RegisteredUserUtils.updateRegisteredUser(appUser)
        // Login over a link that is already up changes no connection state, so recompute won't run.
        LinkWakeLock.refresh()
        // Logout stops the keepalive ping and port-mode loops (RegisteredUserUtils.logout) and
        // nothing else restarted them, so after a re-login the ping — and the group-status check
        // its reply carries — stayed off. Idempotent; costs two timer wakeups while no link is up.
        if (isLogin) PortUtils.startUpdatingPort()
        // The radio learned the old AppId in the handshake's UPDATE_ADDRESS; tell it the new one.
        // The handshake's own setAppUser calls keep the AppId, so they don't trigger this. With no
        // link up there is nothing to tell, and the next handshake sends it anyway.
        if (isLogin && BleManager.isUSBConnected) {
            // A USB link outlives logout (BLE does not: logout unpairs). Its last handshake ran for
            // the previous user — or never ran at all, if the port opened while logged out — so
            // the whole handshake runs again, groups included. It sends UPDATE_ADDRESS itself.
            BittelUsbManager2.onLoginWithUsbUp()
        } else if (appUser.appId.isNotBlank() && appUser.appId != previous?.appId && DataManager.isLinkUp()) {
            DataManager.getStardustPackageHandler().onRegisteredAppIdChanged()
        }
    }

    /**
     * Reads the registration and writes [transform]'s result in one step, under the same lock as
     * [setAppUser] and [removeAppUser] (JVM monitors are reentrant). A logout or an App ID
     * change landing between a separate read and write would otherwise be undone by it. A no-op
     * while logged out: there is nobody to update.
     */
    @Synchronized
    internal fun updateAppUser(transform: (RegisterUser) -> RegisterUser): RegisterUser? {
        val current = RegisteredUserUtils.currentUserFlow.value ?: return null
        return transform(current).also { setAppUser(it) }
    }

    @Synchronized
    fun removeAppUser() : Boolean{
        // Prefs first: RegisteredUserUtils reloads the user from prefs whenever its in-memory copy
        // is null, so clearing memory first let any read in between log the user straight back in.
        getPrefs().edit { remove(KEY_APP_USER) }
        RegisteredUserUtils.updateRegisteredUser(null)
        // A USB link survives logout, so no connection-state change would release the lock.
        LinkWakeLock.refresh()
        return true
    }

    fun getAppUser() : RegisterUser? {
        val userString = getPrefs().getString(KEY_APP_USER, "")
        if(!userString.isNullOrEmpty()) {
            return Gson().fromJson(userString, RegisterUser::class.java)
        }
        return null
    }

    fun getEspPortSelected() : Boolean {
        return getPrefs().getBoolean(KEY_ESP_PORT, true)
    }

    fun setEspPort(isSelected : Boolean){
        getPrefs().edit { putBoolean(KEY_ESP_PORT, isSelected) }
    }

    fun getFirebaseToken() : String?{
        return getPrefs().getString(KEY_FIREBASE_TOKEN, "")
    }

    fun setUser(user : String?){
        getPrefs().edit { putString(KEY_USER_OBJ, user) }
    }

    fun removeUser () : Boolean {
        getPrefs().edit { remove(KEY_USER_OBJ) }
        return true
    }

    fun getUser() : User? {
        val userString = getPrefs().getString(KEY_USER_OBJ, "")
        if(!userString.isNullOrEmpty()) {
            val user = Gson().fromJson(userString, User::class.java)
            return user
        }
        return null
    }

    fun setDeveloperMode(isDeveloper : Boolean = false) {
        getPrefs().edit { putBoolean(KEY_DEVELOPER, isDeveloper) }
    }

    fun isDeveloperMode() : Boolean{
        return getPrefs().getBoolean(KEY_DEVELOPER, false)
    }

    private fun getPreferencesBoolean(key :String) : Boolean {
        return getPrefs().getBoolean(key, false)
    }

    private fun getPreferencesInt(key :String, default : Int = 0) : Int {
        return getPrefs().getInt(key, default)
    }

    private fun getPreferencesString(key :String, default : String = "") : String? {
        return getPrefs().getString(key, default)
    }

    fun getAudioGain() : Float{
        return getPrefs().getFloat( KEY_AUDIO_GAIN, 50.toFloat())
    }

    fun setAudioGain(gain: Float) {
        getPrefs().edit { putFloat(KEY_AUDIO_GAIN, gain) }
    }

    fun getNoiseSuppressorEnableState() : Boolean {
        return getPreferencesBoolean(KEY_ENABLE_NOISE_SUPPRESSOR)
    }

    fun setNoiseSuppressorEnableState(enabled: Boolean) {
        getPrefs().edit { putBoolean(KEY_ENABLE_NOISE_SUPPRESSOR, enabled) }
    }

    fun getAcousticEchoControl(): Boolean {
        return getPreferencesBoolean(KEY_ENABLE_ACOUSTIC_ECHO_CONTROL)
    }

    fun getCodecAudioSource(): Int {
        val key = getPreferencesString(KEY_CODEC_RECORDING_TYPE)
        return KEY_TO_AUDIO_SOURCE[key] ?: MediaRecorder.AudioSource.MIC
    }

    fun setCodecAudioSource(audioSource: Int) {
        val key = AUDIO_SOURCE_TO_KEY[audioSource]
        getPrefs().edit { putString(KEY_CODEC_RECORDING_TYPE, key) }
    }

    fun getAIAudioSource(): Int {
        val key = getPreferencesString(KEY_AI_RECORDING_TYPE)
        return KEY_TO_AUDIO_SOURCE[key] ?: MediaRecorder.AudioSource.MIC
    }

    fun setAIAudioSource(audioSource: Int) {
        val key = AUDIO_SOURCE_TO_KEY[audioSource]
        getPrefs().edit { putString(KEY_AI_RECORDING_TYPE, key) }
    }


    fun getEnablePttSound(): Boolean {
        return getPrefs().getBoolean(KEY_ENABLE_PTT_SOUND, true)
    }

    fun getIsStardustServerBitEnabled(): Boolean {
        return getPrefs().getBoolean(KEY_BITTEL_BIT_SERVER, false)
    }

    fun getConnectivityToggles(): MutableSet<String>? {
        val defaults = mutableSetOf(DataManager.appContext.getString(R.string.bluetooth))
        return getPrefs().getStringSet(KEY_SELECT_CONNECTIVITY_OPTIONS, defaults)
    }

    fun getConfigSaved(): Boolean {
        return getPreferencesBoolean(KEY_IS_CONFIG_SAVED)
    }

    fun setConfigSaved() {
        getPrefs().edit { putBoolean(KEY_IS_CONFIG_SAVED, true) }
    }

    fun isBittelAck(): Boolean {
        return getPrefs().getBoolean(KEY_BITTEL_ACK, false)
    }

    fun getLocationInterval(): Int {
        val value = getPreferencesString(KEY_LOCATION_INTERVAL, "4")
        return (value?.toInt() ?: 4) * 1000

    }

    fun setLocationInterval(interval: String) {
        getPrefs().edit().putString(KEY_LOCATION_INTERVAL, interval).apply()
    }

    fun getLocationPriority(): Int {
        val priority = getPreferencesString(KEY_LOCATION_PRIORITY, "100")
        if (priority == "100") {
            return LocationRequest.PRIORITY_HIGH_ACCURACY
        } else if (priority == "102") {
            LocationRequest.PRIORITY_BALANCED_POWER_ACCURACY
        } else if (priority == "104") {
            LocationRequest.PRIORITY_LOW_POWER
        }
        return LocationRequest.PRIORITY_HIGH_ACCURACY

    }

    fun getLocationAccuracy(): Int {
        val value = getPreferencesString(KEY_LOCATION_ACCURACY, "200")
        return value?.toInt() ?: 100
    }

    fun getSelectedSOSMain(): String {
        return getPreferencesString(KEY_SOS_SELECTED_1, "") ?: ""
    }

    fun getSelectedSOSSub(): String {
        return getPreferencesString(KEY_SOS_SELECTED_2, "") ?: ""
    }

    fun getEqBand(bandNum: Int): Int {
        val default = when (bandNum) {
            0 -> {
                -14
            }

            1 -> {
                -13
            }

            2 -> {
                0
            }

            3 -> {
                8
            }

            4 -> {
                -6
            }

            else -> {
                0
            }
        }
        return getPreferencesInt(KEY_EQ_BAND + bandNum, default) * 100
    }

    fun setExportDataOnLogout(save: Boolean) {
        getPrefs().edit { putBoolean(KEY_EXPORT_SESSION_DATA_ON_LOGOUT, save) }
    }

    fun getExportDataOnLogout(): Boolean {
        return getPrefs().getBoolean(KEY_EXPORT_SESSION_DATA_ON_LOGOUT, false)
    }

    /**
     * Use it from DataManager.updateSavePTTFilesRequired only!!!
     * */
    fun setSavePTTFiles(save: Boolean) {
        getPrefs().edit { putBoolean(KEY_SAVE_PTT_FILES, save) }
    }

    /**
     * Use it from DataManager.getSavePTTFilesRequired only!!!
     * */
    fun getSavePTTFiles(): Boolean {
        return getPrefs().getBoolean(KEY_SAVE_PTT_FILES, true)
    }

    fun getPTTTimeout(): Int {
        val value = getPreferencesInt(KEY_PTT_TIMEOUT, 45)
        return value.times(1000)
    }

    fun setLastOpenedChat(chatId: String) {
        getPrefs().edit { putString(KEY_LAST_USER, chatId) }
    }

    fun getLastOpenedChat(): String {
        return getPreferencesString(KEY_LAST_USER, "") ?: ""
    }

    fun setAdminMode(snifferMode: SnifferMode) {
        getPrefs().edit { putInt(KEY_ADMIN_MODE, snifferMode.type) }
    }

    fun getAdminMode(): SnifferMode {
        val type = getPrefs().getInt(KEY_ADMIN_MODE, 0)
        return SnifferMode.entries[type]
    }

    fun getAdminLocalMode(): AdminUtils.AdminLocal {
        val context = DataManager.appContext
        val type =
            getPrefs().getString(KEY_ADMIN_LOCAL_MODE, context.getString(R.string.regular))
        when (type) {
            context.getString(R.string.regular) -> {
                return AdminUtils.AdminLocal.Regular
            }

            context.getString(R.string.admin) -> {
                return AdminUtils.AdminLocal.Admin
            }

            context.getString(R.string.superUser) -> {
                return AdminUtils.AdminLocal.SuperUser
            }
        }
        return AdminUtils.AdminLocal.Regular
    }

    fun setOutputDevice(outputDevice: String) {
        getPrefs().edit { putString(KEY_OUTPUT_DEFAULT, outputDevice) }
    }

    fun setInputDevice(inputDevice: String) {
        getPrefs().edit { putString(KEY_INPUT_DEFAULT, inputDevice) }
    }

    fun getOutputDevice(): Int {
        val audioSourceString = getPreferencesString(KEY_OUTPUT_DEFAULT)
        if (audioSourceString != null) {
            audioSourceString.let {
                return when (it) {
                    KEY_DEFAULT_AUDIO_OUTPUT -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    KEY_DEFAULT_AUDIO_OUTPUT_WIRED_HEADPHONES -> AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    KEY_DEFAULT_AUDIO_OUTPUT_USB_HEADSET -> AudioDeviceInfo.TYPE_USB_HEADSET
                    KEY_DEFAULT_AUDIO_OUTPUT_EARPIECE -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    KEY_DEFAULT_AUDIO_OUTPUT_BLUETOOTH -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_HDMI -> AudioDeviceInfo.TYPE_HDMI
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_BLUETOOTH_A2DP -> AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_REMOTE_SUBMIX -> AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_UNKNOWN -> AudioDeviceInfo.TYPE_UNKNOWN
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_AUX_LINE -> AudioDeviceInfo.TYPE_AUX_LINE
                    KEY_DEFAULT_AUDIO_OUTPUT_TYPE_TEL -> AudioDeviceInfo.TYPE_TELEPHONY
                    else -> {
                        AudioDeviceInfo.TYPE_UNKNOWN
                    }
                }
            }
        } else {
            return AudioDeviceInfo.TYPE_UNKNOWN
        }
    }

    fun getInputDevice(): Int {
        val audioSourceString = getPreferencesString(KEY_INPUT_DEFAULT)
        if (audioSourceString != null) {
            audioSourceString.let {
                when (it) {
                    KEY_DEFAULT_AUDIO_INPUT -> return AudioDeviceInfo.TYPE_BUILTIN_MIC
                    KEY_DEFAULT_AUDIO_INPUT_DEFAULT -> return AudioDeviceInfo.TYPE_UNKNOWN
                    KEY_DEFAULT_AUDIO_INPUT_WIRED_HEADPHONES -> return AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    KEY_DEFAULT_AUDIO_INPUT_USB_HEADSET -> return AudioDeviceInfo.TYPE_USB_HEADSET
                    KEY_DEFAULT_AUDIO_INPUT_USB_DEVICE -> return AudioDeviceInfo.TYPE_USB_DEVICE
                    KEY_DEFAULT_AUDIO_INPUT_EARPIECE -> return AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    KEY_DEFAULT_AUDIO_INPUT_BLUETOOTH -> return AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    else -> {
                        return AudioDeviceInfo.TYPE_UNKNOWN
                    }
                }
            }
        } else {
            return AudioDeviceInfo.TYPE_UNKNOWN
        }
    }

    fun setPresets(preset: List<Preset>) {
        val presetJson = Gson().toJson(preset) // Convert list to JSON
        getPrefs().edit { putString(KEY_LAST_PRESETS, presetJson) } // Save JSON as a string
    }

    fun getPresets(): List<Preset>? {
        val carriersJson = getPrefs().getString(KEY_LAST_PRESETS, null)

        return if (!carriersJson.isNullOrEmpty()) {
            val type = object :
                TypeToken<List<Preset>>() {}.type // Define the type of List<Carrier>
            Gson().fromJson<List<Preset>>(
                carriersJson,
                type
            ) // Convert JSON string back to List<Carrier>
        } else {
            null
        }
    }

    fun setCarriers(carriers: List<Carrier>, index: Int? = null) {
        val gson = GsonBuilder()
            .registerTypeAdapter(Carrier::class.java, CarrierSerializer())
            .create()

        val carriersJson = gson.toJson(carriers)
        val key = "$KEY_LAST_CARRIERS${index ?: ""}"
        getPrefs().edit { putString(key, carriersJson) }
    }

    fun getCarriers(index: Int? = null): List<Carrier>? {
        val key = "$KEY_LAST_CARRIERS${index ?: ""}"
        val carriersJson = getPrefs().getString(key, null)

        return if (!carriersJson.isNullOrEmpty()) {
            val type =
                object : TypeToken<List<Carrier>>() {}.type // Define the type of List<Carrier>
            Gson().fromJson<List<Carrier>>(
                carriersJson,
                type
            ) // Convert JSON string back to List<Carrier>
        } else {
            null
        }
    }

    fun getCarrier(key: String): Carrier? {
        val carriersJson = getPrefs().getString(key, null)

        return if (!carriersJson.isNullOrEmpty()) {
            val type = object : TypeToken<Carrier>() {}.type // Define the type of List<Carrier>
            Gson().fromJson<Carrier>(
                carriersJson,
                type
            ) // Convert JSON string back to List<Carrier>
        } else {
            null
        }
    }

    fun setLocationFormat(locationFormat: String) {
        getPrefs().edit { putString(KEY_LOCATION_FORMAT, locationFormat) }
    }

    fun getLocationFormat(): String {
        return getPrefs().getString(KEY_LOCATION_FORMAT, "") ?: ""
    }

    fun getAlertDest(): String {
        return getPrefs().getString(KEY_ALERT_DEST, "") ?: ""
    }

    fun setAlertDest(dest: String) {
        getPrefs().edit { putString(KEY_ALERT_DEST, dest) }

    }

    fun getRSSIReportSource(): String {
        return getPrefs().getString(KEY_RSSI_SOURCE, "") ?: ""
    }

    fun setRSSIReportSource(dest: String) {
        getPrefs().edit { putString(KEY_RSSI_SOURCE, dest) }

    }

    fun getKeyNameCrypto(): String {
        return getPrefs().getString(KEY_KEY_NAME, "Default") ?: "Default"
    }

    fun setKeyNameCrypto(dest: String) {
        getPrefs().edit { putString(KEY_KEY_NAME, dest) }
    }

    /**
     * The security-wipe tripwire: once set, `DataManager.init` refuses to start.
     *
     * Reads our own store, falling back **once** to the plugin-context store
     * this flag used to live in, so a device erased by an older build still
     * comes back armed. See [setIsErased] for why that store never worked.
     */
    fun getIsErased(): Boolean {
        val prefs = getPrefs()
        if (prefs.contains(KEY_ERASE)) return prefs.getBoolean(KEY_ERASE, false)

        val legacy = runCatching {
            DataManager.pluginContext.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .getBoolean(KEY_ERASE, false)
        }.getOrDefault(false)

        // Adopt it so the fallback runs at most once per install.
        prefs.edit(commit = true) { putBoolean(KEY_ERASE, legacy) }
        return legacy
    }

    /**
     * Records that the device has been wiped.
     *
     * Uses `commit()`, not `apply()`: the only caller is
     * `EraseUtils.handleDelete`, which kills the process about a second later.
     * An asynchronous write is not guaranteed to reach disk first, and this
     * flag is worthless if it does not survive the restart.
     *
     * Previously this wrote through `DataManager.pluginContext`. That never
     * worked: ATAK loads plugins into its own process under its own UID
     * (measured: ATAK 10506, this plugin's package 10517, no `sharedUserId`),
     * so the plugin package's data directory is not writable from here.
     * `apply()` swallowed the resulting IO failure, and the flag was silently
     * lost on every restart — the wipe happened, but the tripwire never
     * re-armed.
     */
    fun setIsErased(isErased: Boolean) {
        getPrefs().edit(commit = true) { putBoolean(KEY_ERASE, isErased) }
    }

    fun getIsManualLocation(): Boolean {
        return getPrefs().getBoolean(KEY_LOCATION_MANUAL, false)
    }

    fun setIsManualLocation(isErased: Boolean) {
        getPrefs().edit { putBoolean(KEY_LOCATION_MANUAL, isErased) }
    }


    fun isLocationSplitEnabled(): Boolean =
        getPrefs().getBoolean(KEY_SPLIT_LOCATIONS, false)

    fun setLocationSplitEnabled(enabled: Boolean) =
        getPrefs().edit { putBoolean(KEY_SPLIT_LOCATIONS, enabled) }

    fun observeLocationSplitEnabled(): Flow<Boolean> = callbackFlow {
        val prefs = getPrefs()
        trySend(prefs.getBoolean(KEY_SPLIT_LOCATIONS, false))

        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            if (key == null || key == KEY_SPLIT_LOCATIONS) {
                trySend(p.getBoolean(KEY_SPLIT_LOCATIONS, false))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun setCodecType(codecType: RecorderUtils.CODE_TYPE) {
        getPrefs().edit { putInt(KEY_INPUT_CODEC, codecType.id) }
    }

    fun setResilience(resilience: Resilience) {
        getPrefs().edit { putInt(KEY_RESILIENCE, resilience.value) }
    }

    fun getResilience(): Resilience {
        val savedLocal = getPrefs().getInt(KEY_RESILIENCE, 60)
        val resilience = when (savedLocal) {
            20 -> Resilience.Low
            60 -> Resilience.Medium
            120 -> Resilience.High
            else -> Resilience.Medium
        }
        return resilience
    }

    fun setFileSendingProtocol(protocol: FileSendingProtocol) {
        getPrefs().edit { putString(KEY_FILE_SENDING_PROTOCOL, protocol.name) }
    }

    fun getFileSendingProtocol(): FileSendingProtocol {
        val name = getPrefs().getString(KEY_FILE_SENDING_PROTOCOL, null)
        return FileSendingProtocol.entries.find { it.name == name } ?: FileSendingProtocol.Default
    }

    fun setFileCompressionType(type: FileCompressionType) {
        getPrefs().edit { putString(KEY_FILE_COMPRESSION_TYPE, type.name) }
    }

    fun getFileCompressionType(): FileCompressionType {
        val name = getPrefs().getString(KEY_FILE_COMPRESSION_TYPE, null)
        return FileCompressionType.entries.find { it.name == name } ?: FileCompressionType.Default
    }

    fun getCodecType(): RecorderUtils.CODE_TYPE {
        val codecId = getPrefs().getInt(KEY_INPUT_CODEC, RecorderUtils.CODE_TYPE.CODEC2.id)
        return when (codecId) {
            RecorderUtils.CODE_TYPE.CODEC2.id -> RecorderUtils.CODE_TYPE.CODEC2
            RecorderUtils.CODE_TYPE.AI.id -> RecorderUtils.CODE_TYPE.AI
            else -> RecorderUtils.CODE_TYPE.CODEC2
        }
    }

    @Deprecated("As there is no option to update this value from app now this function is unavailable")
    fun setAudioDecodeType(decodeMode: WavTokenizerDecoder.DecodeMode) {
//        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
//        prefs.edit()
//            .putString(KEY_DEFAULT_AUDIO_DECODE_TYPE, decodeMode.name) // save enum as string
//            .apply()
    }

    @Deprecated("As there is no option to update this value from app now it will return WavTokenizerDecoder.DecodeMode.Combined")
    fun getAudioDecodeType(): WavTokenizerDecoder.DecodeMode {
//        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
//        val saved = prefs.getString(KEY_DEFAULT_AUDIO_DECODE_TYPE, null)
//
//        return try {
//            if (saved != null) WavTokenizerDecoder.DecodeMode.valueOf(saved)
//            else WavTokenizerDecoder.DecodeMode.Combined   // default value
//        } catch (e: Exception) {
//            WavTokenizerDecoder.DecodeMode.Combined        // fallback if corrupted
//        }
        return WavTokenizerDecoder.DecodeMode.Combined
    }

    @Deprecated("As there is no option to update this value from app now this function is unavailable")
    fun setAudioModelType(model: WavTokenizerDecoder.ModelType) {
//        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
//        prefs.edit()
//            .putString(KEY_DEFAULT_AUDIO_MODEL_TYPE, model.name) // save enum as string
//            .apply()
    }

    @Deprecated("As there is no option to update this value from app now it will return WavTokenizerDecoder.ModelType.General")
    fun getAudioModelType(): WavTokenizerDecoder.ModelType {
//        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
//        val saved = prefs.getString(KEY_DEFAULT_AUDIO_MODEL_TYPE, null)
//
//        return try {
//            if (saved != null) WavTokenizerDecoder.ModelType.valueOf(saved)
//            else WavTokenizerDecoder.ModelType.General   // default value
//        } catch (e: Exception) {
//            WavTokenizerDecoder.ModelType.General        // fallback if corrupted
//        }
        return WavTokenizerDecoder.ModelType.General
    }

    /**
     * Persist the most recent list of SOS destination IDs (contact / chat /
     * device IDs the user broadcast SOS to). Stored as a JSON-serialised
     * `List<String>` so the order — typically "most-recent-first" — is
     * preserved across app restarts.
     *
     * Pass an empty list to clear the stored history.
     */
    fun saveLastSosDestinations(sosDestinations: List<String>) {
        val json = Gson().toJson(sosDestinations)
        getPrefs().edit { putString(KEY_SOS_LAST_DESTINATIONS, json) }
    }

    /**
     * Returns the most recent list of SOS destination IDs previously stored
     * via [saveLastSosDestinations], or an empty list when nothing has been
     * saved yet / the stored value is corrupted.
     */
    fun getLastSosDestinations(): List<String> {
        val json = getPrefs().getString(KEY_SOS_LAST_DESTINATIONS, null)
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            Gson().fromJson<List<String>>(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}


