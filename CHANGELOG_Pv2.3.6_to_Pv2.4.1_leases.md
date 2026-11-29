# Changelog: `Pv2.3.6` → `Pv2.4.1_leases`

**Range:** `Pv2.3.6` (merge-base `4220278`) … `d17b855` (2026-10-19)
**Merged in along the way:** `origin/Pv2.3.6`, `Pv2.4.02`, `origin/master`, `connectivity_architecture_update`, `contacts_management`

> Covers committed history only. The first section covers `a4eb8d5..d17b855`, and everything below it covers `Pv2.3.6..a4eb8d5`.

---

# Update: one `observeCarriers()` (2026-11-29)

> Fixes the compile error the merge `3d3639c` introduced: `observeCarriers()` was declared twice, as `StateFlow` (from `1d8c7ba`, shipped in `0.0.324`) and as `Flow` (from `67f2ccd`). The `Flow` one stays.
> **Version:** not bumped. Narrowing the return type from `0.0.324` is breaking, so the next release needs a major bump.

## ⚠️ Breaking changes for SDK consumers

- **`StardustAPI.observeCarriers()` returns `Flow<List<Carrier>>`, not `StateFlow<List<Carrier>>`** (as in `0.0.324`). Code that reads `.value` no longer compiles.
  - **Migration:** for the current list, call `getCarriers()` (null before the first configuration). For updates, `collect` the flow. Do not wrap it in `stateIn`/`distinctUntilChanged`: see below.

## Behaviour changes against `0.0.324`

- **One source of truth.** `observeCarriers()` and `getCarriers()` read the same RD list, so they always agree. The `0.0.324` stream was a separate copy.
- **RD4 is left out**, as `getCarriers()` always did.
- **An RD selection change is delivered.** The RDs are edited in place, so the list after the change equals the one before. A `StateFlow` drops a value equal to the last one; this flow does not. Expect an "equal" list to mean "something changed".
- **Empty before the first configuration**, and empty on disconnect.
- **Conflated:** a burst may skip to its last list. Values arrive in the collector's context; collecting registers an observer on the main thread, removed when collection ends.

## Notes

- Not tested on a radio, or on either firmware generation (before or after 24.0.7).

---

# Update: continuous wave (CW) commands — `24f97b7` (2026-11-17)

> Covers this commit and the uncommitted xcvr payload follow-up; commits between `7b3ff8a` and `24f97b7` are not in this changelog yet.
> **Version:** not bumped. The new `StardustOpCode` entries are breaking, so the next release needs a major bump.
> Plugin integration guide: [`CW_APP_GUIDE.md`](CW_APP_GUIDE.md).

## ⚠️ Breaking changes for SDK consumers

- **Four new `StardustOpCode` entries:** `ACTIVATE_CW` (0x08), `TERMINATE_CW` (0x09), `ACTIVATE_CW_RESPONSE` (0x88) and `TERMINATE_CW_RESPONSE` (0x89). Every exhaustive `when` over `StardustOpCode` needs the cases or an `else`.

## New

- **`DataManager.activateCW(context, carrier): CwCommandResult`** sends ACTIVATE_CW. The carrier's xcvr goes in the control byte's delivery type, the same as text and PTT, and also as a one-byte payload holding the xcvr index (RD1 → 0 … RD4 → 3).
- **`DataManager.terminateCW(context): CwCommandResult`** sends TERMINATE_CW with the default control byte. No data payload.
- **`DataManager.CwCommandResult`**: `Queued`, or `NotConfigured` when there is no registered app user or radio ID (nothing is sent).
- **`DataManager.cwResponses: SharedFlow<CwResponse>`** carries the radio's 0x88 / 0x89 replies as `Ack`, `Nack` or `Unrecognised(status)`, decoded from the first data byte (0x01 ack, 0x02 nack). It is hot with no replay.
- **`DataManager.CwCommand`** (`ACTIVATE`, `TERMINATE`) says which command a reply belongs to.

## Notes

- CW commands are not added to the ack-wait list. They still wait behind a text message that is waiting for its ack.
- Not tested on a radio, or on either firmware generation (before or after 24.0.7).

---

# Update: logging and four fixes — `eaaefbc` … `7b3ff8a` (2026-11-04, 5 commits)

> Covers these five commits only; commits between `d17b855` and `b2b8c95` are not in this changelog yet.
> **Version:** not bumped. The `writeDebugToFile` removal is breaking, so the next release needs a major bump.

## ⚠️ Breaking changes for SDK consumers

- **`StardustLog.writeDebugToFile` is removed** (`eaaefbc`). Set `StardustLog.isDebugBuild` from the host's build type instead. Unset means release.
- **The untyped `StardustLog.d/i/w/v(tag, msg)` are removed** (`eaaefbc`). The typed forms are internal. `e(tag, msg, tr)` is unchanged.
- **Timber is no longer a dependency** (`eaaefbc`). A host that used it through this SDK must declare it itself.

## Behaviour changes with an unchanged signature

- **Logging** (`eaaefbc`):
  - Every d/i/w line carries a type and is switched per type. The default is INFO for every type and DEBUG for SOS. A release build never logs d.
  - Errors are always logged.
  - About 260 former Timber lines now print, because Timber was never planted.
- **Log files** (`eaaefbc`): `stardust-<startMillis>.log`, one per hour and per start, deleted after 7 days, 4 MB in all. Files in the old `stardust.log` / `stardust.N.log` layout age out the same way. Each line carries its type (`W/PTT/Tag`).
- **Packets from different senders** (`de4685d`): identical packets from two senders within 1 s are no longer dropped as duplicates.
- **Address replies** (`e87d35f`): an address reply that does not parse now retries REQUEST_ADDRESS (failing after the maximum attempts) instead of stalling the handshake.
- **WAV writes** (`7b3ff8a`): a failed WAV write on the legacy AI send path no longer saves a PTT history row.

## Fixes

- `f4cf308`: the ReedSolomon length check's exception message was `0`.
- `eaaefbc`:
  - Failures that only reached debug logs are now errors: mic lost mid-transmission, inbound PTT dropped, SOS not forwarded, a file package with no open transfer, a text without its last part, and an empty location sent.
  - The three silent `?: return` drops in PTT send now log an error.
  - Logging can no longer throw into the caller.
  - Per-frame and per-packet failures log once per run instead of filling the file.

---

# Update: `a4eb8d5` → `d17b855` (2026-10-07 … 2026-10-19, 47 commits)

> **Version:** still published to mavenLocal as `0.0.300`. Several commits below ask for a version bump before release, and none has been done yet. JitPack `0.0.317` (`3f54c8b`) predates most of this section.

## ⚠️ Breaking changes for SDK consumers (this update)

### New abstract methods on `StardustAPI`
Any other implementer must add them.
- `getChannelTimeoutMs(carrier, functionality)` returns how long an RD may stay silent before TX or RX is given up. It was added as `getTxTimeoutMs` (`1c6556c`) and renamed (`b364659`).
- `isCodecAvailable(codeType)` (`3dbeb7c`): after a hot reinstall into a running ATAK, a codec's native library can stay bound to the old plugin copy until ATAK restarts.

### Changed signatures and types
- **`MessageState.SENDING` (id 7)** is new (`f40f347`). Outgoing multi-part texts and files are saved as SENDING, with a `SendProgress` on the row. Every `when` over `MessageState` needs the case.
- **`setSosDestination(...)`** returns `SosDestinationUpdate` (`Queued`, `NoLocalIdentity`, `NoSosTransceiver`, `InvalidDestinationId`) instead of returning silently (`5277007`). The id is validated as 1–8 hex digits. `updateSosDestinations` is deprecated and delegates to it.
- **`FileTransferData`:**
  - `Receive.originalSize` and `Send.originalSize` (0 = unknown) are new (`770dd01`, `d17b855`).
  - `Receive.spare` is new, and so is `estimatedTransferSeconds()` (`fa5260a`).
  - The new parameters are trailing and defaulted: source-compatible, **not binary-compatible**.
- `MessageExtraData.Attachment.originalSize` (null = unknown).
- `FileSender.fitsOnWire(payloadBytes)` / `maxPayloadBytes()` and `FileFailure.TOO_LARGE` (`3c4fb56`). The limit is 65,535 packages.
- File-state callbacks report preparing / sending / failed (`3c4fb56`).
- `Carrier.fNumber` (1–9) is new (`29fd7d8`). `Carrier.equals` ignores it.
- `RegisterUser.iconKey` is new (`91d7ecd`).
- New `AppRepository` methods:
  - `deleteContact(contact)` removes the contact and its chat (`8ad70a4`).
  - `archiveChatMessages(chatId)` (`02f36db`).
  - `archivableMessageCount` (`7064466`).
  - `chatIdForContactOrCreate` (`eea7180`).
- New enum `SoundChannel`: each sound plays on its own stream with its own volume level (`a8b0661`).

### Behaviour changes with an unchanged signature
- **PTT stream ids** are `groupId_senderId` (`senderId` for a direct PTT), one stream per talker (`2a85708`). The raw packet source never matched the host's id, so before this `setPttVolume` reached no group stream.
- **`setPttVolume` above `1f` is a boost** (LoudnessEnhancer, `2000·log10(level)` mB).
- **A file send finishes after the last package's TxEnd**, not when it is queued (`f40f347`).
- **No link →** a text or file is recorded FAILED with reason DISCONNECTED instead of being queued. A link with no RD for TEXT is FAILED with reason ERROR instead of producing no row (`b0c5614`).
- **Incoming text cut short** (LAST never came) is RECEIVED with a failure reason, so it counts as unread (`431efd7`, replacing the FAILED rule from `f40f347`).
- **Text pacing** uses measured airtime, e.g. 1279 ms per part at 8 kHz HR instead of 800 ms (`32414c7`).
- **Radio events carry the F-numbered carrier** (`29fd7d8`, which reverts `1880c5c`).
- **Contact saves** run in one Room transaction (`10085a5`). An id's messages move with the id, and messages of an id that leaves for nobody are archived (`996c832`).

### Wire format
- **The file start package** gains a 3-byte big-endian original size after the 50-byte name (`770dd01`). A start package from an older sender parses as 0 (unknown).
- **Only the final file package carries LAST** (`46cc36d`). Before this, every file package and contact share was marked LAST. SOS now sets LAST explicitly.

## 📡 Radio, RD and timing
- `PacketAirtime` is one static table for FILE, TEXT and CHANNEL_TIMEOUT per bandwidth (`32414c7`, `414fc3d`, `b364659`). An unknown bandwidth uses the 8 kHz row. ST is unmeasured and stays at 4000 ms.
- Long incoming texts are joined (`IncomingTextAssembler`). Multi-part sends are paced on TxEnd/TXFinish (`3f54c8b`).
- A file package moves on at its TxEnd or its FILE-airtime timer, not at TXFinish (`167a566`). The firmware seen so far ends file packages with TXFinish, so the timer paces file sends for now.
- `getTxTimeoutMs` looks up bandwidth by F (`bandwidthForF`), not by slot (`29fd7d8`).
- The saved RD list takes each RD's F from the arriving configuration, and is saved again when an F changed.
- `PresetChange` re-reads the configuration (`READ_STATUS`), so an RD edited on the radio reaches the host (`31a7fe3`, not verified on device).
- The carrier list published is the one for the preset just set, not the previous one (`f1a1639`).
- File and Image are allowed on LR (`a6e2608`).

## 📁 File transfer
- In-flight texts and files settle by what actually got through (SENT or FAILED with a reason) on disconnect, a send-loop error, or the startup sweep (`f40f347`).
- A disconnect clears the send queue, resend timer and ACK waits.
- Receives:
  - A receive completes on timeout or disconnect when Reed-Solomon can rebuild it (`canRecover`).
  - After a MISSING or DISCONNECTED failure, a receive stays open for 120 s. Late packages can complete it on the same row (`aa9e75b`), or return it to RECEIVING (`fa5260a`).
  - Each `FileReceiver` runs on its own serial IO lane. Settling (decode, gunzip, write) is off the main thread (`9b38654`).
  - A corrupt start header (spare > total) is recorded as an ERROR instead of crashing the host. Out-of-range and repeated packages are dropped.
  - The file is assembled by the encoder's own parity layout (`3e20a03`). Before this, more than 255 packages could write parity into the file.
  - A RECEIVED row stores the decompressed length as `originalSize` (`d17b855`).
- Sends:
  - A failure during preparation is recorded on the row, and preparation stops (`3e20a03`).
  - `removeSendTimer` no longer wipes the posted `finishSending`.
  - An empty file fails with ERROR.
  - Progress rows are written at most every 2 s (`c7247bf`).

## 👥 Contacts and chats
- Edits change the contact and its chat in place. The chat name is read from the contact. Callsign comparisons are exact (`7064466`).
- `ContactConflictEngine` has an `editing` mode. User ↔ group kind switches happen in place.
- Id caches are invalidated by a Room observer.
- An insert that lands on an existing contact keeps its one chat. `mergeDuplicatePrivateChats` folds duplicate private chats at startup (`e9db396`).
- Contact icons can be edited and are kept through renames. The chat keeps its own copy (`chats.image`) in sync (`91d7ecd`).
- Chats with no messages sort by callsign (`eea7180`).
- Requested-location messages are saved (`3ec74e0`).

## 🎙️ PTT and audio
- The codec availability check runs at the press: an unavailable codec reports `ENCODER_UNAVAILABLE` at once, and the mic doesn't open (`3dbeb7c`).
- `PyTorchInitGate` logs its refusal, and pipeline errors reach `onPipelineError` (`f0cd060`).
- PTT beeps are 12 dB quieter (`bac2371`).

## 🧵 Threading and performance
- `StardustPackage` no longer queries the database in its constructor. Received batches resolve ids once (`PacketIdBatches`, `e4f4c91`).
- USB writes go to the UART on a serial IO lane instead of the caller's thread (`ed01d6a`, not verified on USB).

## 🔌 Connection
- Unpairing BLE while USB carries the session keeps USB Ready (`f11c93c`, not re-verified on hardware).

## 🔍 Diagnostics (strip or gate before release)
- `BleDiag` (`006cffc`), `PttTrace` (`665edb6`) and `TxRxTrace` (`6d0507f`) log ids and states only. **`PttTrace` and `BleDiag` are not gated by a debug flag.**
- A file package that arrives with no open transfer is logged at debug level, with its index only (`58e4bce`).

## 🧪 Tests added
`FileStartValidationTest`, `FileAssemblyTest`, `PacketAirtimeTest`, `TxEndGateFinishTest`, `EventCarrierMappingTest`, `GainTest`, `StreamIdTest`, `PacketIdBatchesTest`, `StaleInFlightSettlementTest` (updated), `ContactConflictEngineEditTest` (JVM). The following run on a device: `ContactEditChatNameTest`, `ContactIdCacheTest`, `ContactKindSwitchTest`, `ContactTransactionTest`, `MessagesOnIdChangeTest`, `MergedInsertChatTest`. The file-wire limit is pinned at its boundary (`0e3d21c`).

---

# `Pv2.3.6` → `a4eb8d5` (2026-10-05, 176 commits)

**Size:** 176 commits, 286 files changed, +25,734 / −12,072 lines

> When this section was written, there were uncommitted edits to `StardustPackageHandler.kt` and `StardustPackageParser.kt`. They are not covered here.

---

## ⚠️ Breaking changes for SDK consumers

### `StardustAPI`: method signatures
Most methods no longer take a `Context`. The SDK now gets its context once from `init`.

| Before (2.3.6) | Now |
|---|---|
| `init(context, fileLocation)` | `init(appContext, pluginContext, fileLocation)` |
| `sendMessage(context, pkg, text)` | `sendMessage(chatId, pkg, text)` |
| `startPTT(context, pkg, codeType)` | `startPTT(chatId, pkg, codeType)` |
| `stopPTT(context, pkg, codeType, file)` | `stopPTT(chatId, pkg, codeType, file)`. `file` is null on the v2 pipeline, but you still have to call it |
| `sendLocation(context, pkg, location)` | `sendLocation(chatId, pkg, location)` |
| `sendImage/sendFile(context, pkg, file, cb, name, ext)` | `sendImage/sendFile(data: FileTransferData.Send, cb: FileSender.OnFileStatusChange): Deferred<Boolean>` |
| `stopSendFile(context)` | `stopSendFile(data: FileTransferData.Send)` cancels one specific transfer |
| `requestLocation(context, pkg)` | `requestLocation(pkg)` |
| `sendSOS(context, pkg, location, type: Int)` | `sendSOS(pkg, location, type: SOSUtils.SOS_REPORT_TYPES?)` |
| `disconnectFromDevice(context)` | `disconnectFromDevice(disconnectByForce: Boolean)` |
| `logout(context)`, `getCarriers(context)`, `sendRealSOS(context, …)`, `AckSOS(context, …)`, `setSecurityKey*(context, …)`, `getSecurityKey(context)`, `reconnectToCurrentDevice(context)`, `canRecord(context)` | Same names without the `context` parameter |
| `readChats(context): LiveData<List<ChatItem>>` | **Removed.** Use `AppRepository` (new DB) |

### `StardustAPICallbacks`: signatures
| Before | Now |
|---|---|
| `receiveSOS(pkg, location, type: Int)` | `receiveSOS(pkg, sosPackage: SOSPackage)` |
| `receiveImage/receiveFile(pkg, file)` | `receiveImage/receiveFile(data: FileTransferData.Receive, file)` |
| `receiveFileStatus(index, percentage, source, destination, fileName, fileEnding, fileType)` | `receiveFileStatus(data: FileTransferData.Receive, percentage)` |
| `receiveFailure(failure: FileReceivedUtils…FileFailure, dataStart)` | `receiveFailure(data: FileTransferData.Receive, failure: FileReceiver.FileFailure)`. A FAILED attachment row is written before the callback fires |
| `onPermissionDenied(deviceName)` | **Removed.** Replaced by `onConnectionUnavailable(reason, deviceName)` (deprecated) or `ConnectionState.Blocked` |
| — | **New, required:** `onPttRecordingStateChanged(event: PttRecordingEvent)` |

### Removed classes and packages
- `FileSendUtils` / `FileReceivedUtils` are replaced by the per-transfer classes **`FileSender`** / **`FileReceiver`**.
- Legacy Room DBs `room/{chats, contacts, messages, friends, beetle_users, logs, sniffer, sos_messages}` were removed. The old chats/contacts/messages schemas survive read-only under `room/legacy_db/`, used only for migration.
- `UsersUtils`, `BittelConnectivityManager`, `TextLogger`, `SnifferManager`, `util/demo/*`, `StardustDefaults`, `StardustLocationPackage` (replaced by `LocationPackage`).
- Old audio players: `PcmStreamPlayer`, `AIDecoder`, `Codec2Decoder`, `AudioReceiverManager`, `AudioPlayerGenerator`, `GenerateAudioPlayer`, `WavFileExporter`.
- Audio filter and config classes moved to `util/audio/filters/` and `util/audio/filters/configs/`. Test-feeder classes moved to `util/audio/tester/`. Update your imports.

### IDs and storage
- IDs are returned from the DB in **lowercase**, and incoming package IDs are parsed in lowercase.
- The DB path and name changed, and the files path changed. Files are removed on logout.
- `AndroidManifest`: `WRITE_EXTERNAL_STORAGE` is now capped at `maxSdkVersion=28`. See [Manifest](#manifest--build).

---

## 🔌 Connection architecture (rewrite)

- **New `transport/` layer:** `Transport` interface, `BleTransport`, `UsbTransport`, `TransportRegistry`, `ConnectionManager`, `DeviceDiscovery`.
- **One connection state:** `ConnectionState` (link and handshake combined), exposed as `StardustAPI.connectionState(): StateFlow<ConnectionState>`. Use `state.transport` and `state.isUsable`.
- `BleManager.updateStatus` and `StardustInitConnectionHandler` now go through `ConnectionManager`. The four separate timers became one policy.
- BLE uses a single GATT stack with a write queue.
- USB moved to coroutine I/O, which fixes the thread and resource leaks. New `UsbDiag` diagnostics. `UsbDevicePermissionHandler` was reworked.
- **New discovery and pairing API:**
  - `scanForDevices(): StateFlow<ScanState>` and `stopScan()`. Already-bonded radios are included, flagged `alreadyBonded`.
  - `connect(address): StateFlow<PairingState>` either bonds or adopts an existing bond.
  - `pairingState()`, `cancelPairing()`, `pairedDevice(): StateFlow<PairedDevice?>`.
  - `CompanionDeviceHelper` (CompanionDeviceManager association), `PairingRepository`, `BlePermissions`.
- **Deprecated (still work):** `scanForDevice()`, `connectToDevice(ScanResult)`, `getAdoptableDevices()`, `adoptDevice()`, and the callbacks `connectionStatusChanged`, `onDeviceInitialized`, `onConnectionUnavailable`, `onScanFailure`, `onAdoptableDevicesFound`. The callbacks now have default empty bodies.
- New enums: `BleUnavailableReason`, `ScanFailure`. New data class: `AdoptableDevice`.
- Fixes:
  - Reconnect, including over USB, plus a USB reconnect timeout.
  - Connecting after pairing, connecting to a newly paired device, and a new connection after a disconnect.
  - Mobile ↔ device unpair, and `unpairDeviceBLE`.
  - Connect is moved to an IO thread, with thread management.
  - State is updated on disconnect.
  - On resync, state is set to `SEARCHING`.
  - `isSearchingToConnect` now counts toward `isDisconnected`.
  - BLE scan results are cleared before a rescan.
  - A pairing delay lets LE start.
  - Exact callsign comparison.
  - Several rounds of pairing and connectivity fixes.
- `StardustInitConnectionHandler` and group sync: see [Group sync on connection](#group-sync-on-connection) below.
- State and connectivity values are only pushed when they change.

### <a id="group-sync-on-connection"></a>Group sync on connection

**Delete-all-groups and add-all-groups are still sent on every connection.** These commits didn't change that.

The init handshake (`StardustInitConnectionHandler`) always runs these steps in order. Each step waits for an ACK, with a 15s timeout and up to 3 attempts:

`REQUESTING_ADDRESSES` → `UPDATING_SMARTPHONE_ADDR` → **`DELETING_GROUPS`** (`GroupsUtils.sendDeleteAllGroups()`) → **`ADDING_GROUPS`** (`GroupsUtils.sendAddAllGroups()`, which sends every group ID in the DB) → `READING_VERSION` → `READING_CONFIGURATION` → `UPDATING_ADMIN_MODE` → `SUCCESS`

| Where init starts | Groups re-sent? |
|---|---|
| BLE: `ClientConnection.startInitIfReady()` | Yes, once per GATT connection. Needs a logged-in user and a paired device. |
| USB, port just opened (`initDataToUsb(freshLink = true)`) | Yes. Handler state is reset first. |
| USB keepalive reconnect (`freshLink = false`) | No, if the handshake already succeeded or is still running. The link never dropped, so the radio still has its groups. |
| Contacts file finished loading (`ContactsFileParserUtil.onFinishLoadData()`) | Yes, if connected. The full init runs again. |
| Ping response reports missing groups (`handlePingResponse`) | Add-all-groups only, with no delete first. |

**What changed in this range:**
- **`5386a9e`, "no need to onInitRunning() on each transitionTo":** `onInitRunning()` used to fire on every step. It now fires once, in `start()`. This only affects the "init running" notification; the same packets are sent.
- **`7668197`, "send delete groups / add groups on update":**
  - **Duplicate removed.** After the update-address ACK, delete-all-groups used to go out twice: once from `GroupsUtils.sendDeleteAllGroups()` and once from the init handler's own copy, which still had a `// TODO` placeholder payload. Now it goes out once per connection, through `GroupsUtils`, with the real payload.
  - **New: push on group edit.** When `AppRepository` adds, edits or deletes a contact that is a group, it sends delete-all-groups to the connected radio right away. Outside init, the ACK is handled by `StardustPackageHandler.handleDeleteGroupsResponse()`, which sends add-all-groups. That ACK triggers `handleAddGroupsResponse()`, which re-reads the config (`READ_STATUS`). Group changes reach the radio without a reconnect.
  - `GroupsUtils` was trimmed to `sendDeleteAllGroups()` and `sendAddAllGroups()`. The per-group add, remove and get-all helpers are commented out.

**Known edge cases (not fixed yet):**
- If `GroupsUtils` has no endpoints (no user or device address), the send is a silent no-op. The step then times out 3 times and init fails, and the logs don't say why.
- If a group is edited while init is in `DELETING_GROUPS` or `ADDING_GROUPS`, the extra responses arrive out of order. A stray add-groups ACK can reach `handleAddGroupsResponse()` and send `READ_STATUS` in the middle of the handshake.

## 🗄️ Database: new unified Room DB

- **`AppDatabase` + `AppRepository`** replace the legacy multi-DB setup. Internal repositories: `ContactsRepository`, `ChatsRepository`, `MessagesRepository`, `RepositoryCaches`, `IdNormalizer`.
- **Entities:**
  - Contacts (`ContactEntity`, `ContactUserIdEntity`, `ContactGroupIdEntity`, `ContactDeviceEntity`, `DeviceEntity`, `FullContactData`)
  - Chats (`ChatEntity`, `ChatParticipantEntity`, `ChatWithParticipants*`, `ShortParticipantInfo`, `ChatType`, `ChatTypeUnseen`)
  - Messages (`MessageEntity`, `MessageType`, `MessageState`, `MessageExtraData`, `FileSummary`, `SosAck`)
- `MessageItem` is replaced by `MessageEntity`. A new `extraData` JSON field uses `kotlinx-serialization`.
- `ChatSummary` is now computed data instead of a DB view, so it stays dynamic.
- **Legacy migration:** `LegacyMigrator` copies data from the old DB to the new one.
- Room schemas are exported to `stardust/schemas/`. There is no destructive fallback, so every schema change needs a real `Migration`.
- **In-flight message rows:**
  - `StaleInFlightSettlement` settles rows left in flight.
  - `FileTransferCancellation` stores the cancel/fail state of file transfers.
  - Received PTT, image and file messages are written to the DB.
  - SOS ACKs are stored.
  - `requestLocation` saves a message.
- **Contact identity audit log:** `ContactIdentityLogEntity`/`Dao`, `IdentityChange`, `IdentityLogRecorder`.
- New queries and helpers:
  - Contacts as a `Flow`, sorted. `getAllContacts()` with a cache.
  - `getAllUserAndDeviceContactRowsExceptUser`.
  - App users without device data.
  - `getChatByChatId`, chat ID by contact ID, full chat participant data.
  - `clearChatMessages`.
  - `observeReceivedMessageCount`.
  - Messages SQL split by type.
  - Device-details update queries.
- Behavior changes and fixes:
  - Saving a message creates the chat if it doesn't exist.
  - The "sender == me" logic was fixed.
  - `chatId` is passed on `sendMessage`.
  - The chat name is unique.
  - Converters are null-safe.
  - A crash in `insertChatWithParticipants` was fixed.
  - When `deviceId` is updated, the user is updated too.
  - Unused tables were removed.

## 👥 Contacts management (new `contacts/` package)

- `ContactDraft`, `ContactDraftValidator`, `ContactOperation`, `ContactConflict`, `ContactConflictEngine`: add and edit contacts with conflict resolution, plus the matching conflict queries.
- If a new contact takes over an existing contact's ID, its chat messages are copied to the new chat.
- **Share and receive contacts:** new `FileType.Contact` and `ContactsFileParserUtil`.
- Fixed a bug in `addContact` when no ID is given.
- Current-user logic updated (`RegisteredUserUtils`).

## 🎙️ PTT: v2 architecture

- New `audio/v2/` pipeline with layers:
  - **domain**
  - **application**: send/receive coordinators, `RecordingSession`, `TransmitSequencer`, `OutboundBuffer`, `StreamRegistry`, `ReceiveStream`, codec registry
  - **adapter**: Codec2 and AI/WavTokenizer encoder and decoder sessions, frame packers, completion policies
  - **framework**: mic capture, playback sinks, `PcmFramer`, `PttWavWriter`, routing and stores
- `PttPipelineFeatureFlag` switches between the legacy and v2 pipelines. `CodecIsolationHarness` is included for testing.
- **New API:**
  - `setPttTarget(chatId, destination)` sets where the hardware J-box PTT button talks.
  - `setPttVolume(streamId, level)` and `setPttMuted(streamId, muted)` set playback per incoming stream.
  - `onPttRecordingStateChanged(PttRecordingEvent)` reports `STARTED → STOPPED → SENT` or `ERROR`, with a `PttRecordingError` reason.
- PTT can be started from the headphones button. A start-recording beep (`ptt_started_beep.mp3`) was added.
- `PcmStreamPlayer` was split into `AIPcmStreamPlayer` and `Codec2PcmStreamPlayer`. All `AudioTrack` logic now lives in the players.
- AI PTT send and receive are saved as a single file.
- Decode and encode use separate locks, so encode-and-send no longer stalls behind decoding.
- Fixed: PTT stack bug, PTT end being cut off, sound-player context, and AI receive.
- Audio stream volume is adjustable. Default gain is now **50**.

## 📁 File transfer

- `FileSender` and `FileReceiver` are now classes, so **multiple concurrent transfers** work. Each one is keyed by transport and transfer signature.
- Send-time calculations moved to static functions. A new file send-time estimate uses `FilePacketAirtime`. `calculateSendTime` text was updated and rounds to whole seconds.
- Cancel and fail states are stored in the DB. Fixed: cancel at 0%, receiver timeout, receive completion.
- `FileOpenUtils`: MIME types are fixed so received files open in the right apps.

## 📡 Radio config, presets and leases

- New config model in `stardust/model/config/`: `Preset`, `Lease`, `Xcvr`, `Bandwidth`, `CarrierType`, `ConfigEnums`, `ConfigWireFormat`, `FirmwareVersion`.
- **New config parsing for firmware `Ver_24.0.7+`**, with legacy and version-control fallbacks. `StardustIncomingConfigurationHandler` was added.
- **Opcodes:**
  - Added: `UPDATE_PRESET_DATA (0x81)`, `SWITCH_PRESET (0x82)`, `SWITCH_PRESET_REQUEST (0x02)`, `UPDATE_SOS_DESTINATION (0x04)`
  - Renamed: `0x84` → `SOS_DESTINATION_UPDATED`
  - Removed: `UPDATE_RX_FREQUENCY (0x02)`
- `switchToPreset(preset: CurrentPreset)` was added to the API.
- Preset leases:
  - Lease frequency calculation fixed to prevent duplicates.
  - Bandwidth calculation fixed.
  - SD300-specific `calculatePresetLeases` removed.
- All RDs are parsed, with an SOS carrier fallback. RD parsing fixed. RD4 is filtered from `getCarriers`. ST is filtered from xcvr.
- The carrier object was reworked (ported from v2.0.7). The carrier is mapped from `StardustPackage` to `StardustAPIPackage` (`StardustPackageApiMapper`). A carrier field was added to S-meter data.
- `normalizedSNR` calculation added. SNR is no longer required for messages.
- `setRSSIReportSourcePresetValue` now goes by `smartphoneBittelId`.
- Model and serial are loaded from XML.

## 🆘 SOS and location

- SOS destination management (update and parse SOS xcvr). The SOS is ACKed on the same RD it arrived on. SOS receive fixed. SOS ACKs saved to the DB.
- `requestLocation` fixed. The src ↔ dest swap in `respondToRequestedLocation` was fixed.
- `LocationPackage` replaces `StardustLocationPackage`. `StardustLocationParser` was reworked.
- Location split setting and `observeLocationSplitEnabled` added in `SharedPreferencesUtil`.

## 📨 Messaging and package handling

- Messages are sent **without waiting for an ACK**.
- `cachePackageIfNeeded` no longer saves app-event packages.
- `parseAddresses` checks for length < 16.
- App events were added.
- Fixed the context bottleneck: context is stored once and the per-call `Context` was removed from the API.

## ⚙️ Shared preferences
- `SharedPreferencesUtil` was updated from v2.4.02. It adds location split and its observer.

## <a id="manifest--build"></a>📦 Manifest and build

- The library manifest now declares what its own code needs:
  - `BLUETOOTH`/`BLUETOOTH_ADMIN` (≤ API 30), `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`
  - `ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION`
  - `MODIFY_AUDIO_SETTINGS`
  - `WRITE_`/`READ_EXTERNAL_STORAGE` capped at API 28
  - Optional `companion_device_setup` feature
- Gradle:
  - Added the `kotlin.plugin.serialization` plugin and `kotlinx-serialization-json:1.6.3`.
  - Room schema export via `kapt room.schemaLocation`.
  - `kotlinx-coroutines-test` for unit tests.
- Removed `.idea/caches/deviceStreaming.xml`.
