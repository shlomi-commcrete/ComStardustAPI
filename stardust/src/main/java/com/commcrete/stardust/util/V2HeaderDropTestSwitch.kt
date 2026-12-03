package com.commcrete.stardust.util

import java.io.File

/**
 * Test switch for the V2 header-loss recovery: drops incoming V2 ("ST1") header packets on purpose,
 * so a device can be made to receive a transfer without its header. A lost header cannot be
 * produced on demand over the air.
 *
 * Off unless the host sets [enabled] — only a debug build may. When on, every incoming header
 * packet reads [FILE_NAME] in ATAK's external cache dir, which adb can write without root:
 *
 *     adb shell 'mkdir -p /sdcard/Android/data/com.atakmap.app.civ/cache/stardust-test'
 *     adb shell 'echo first > /sdcard/Android/data/com.atakmap.app.civ/cache/stardust-test/v2-header-drop'
 *
 * Contents: `first` drops each transfer's first header (copy 0); `all` drops every header packet,
 * copies too; no file or anything else drops nothing. Read per header packet — a few per transfer
 * — so a change applies to the next transfer without a restart.
 */
object V2HeaderDropTestSwitch {

    /** Set true by a debug host only. Off, the file is never read. */
    @JvmStatic
    @Volatile
    var enabled: Boolean = false

    internal const val FILE_NAME = "stardust-test/v2-header-drop"

    /** Whether to drop a header packet with this [copyLevel] (0 = first header). */
    internal fun shouldDrop(copyLevel: Int): Boolean {
        if (!enabled) return false
        val mode = try {
            val dir = DataManager.appContext.externalCacheDir ?: return false
            File(dir, FILE_NAME).takeIf { it.isFile }?.readText()?.trim()
        } catch (e: Exception) {
            // A test switch: unreadable means off, and the transfer is received normally.
            null
        }
        return when (mode) {
            "first" -> copyLevel == 0
            "all" -> true
            else -> false
        }
    }
}
