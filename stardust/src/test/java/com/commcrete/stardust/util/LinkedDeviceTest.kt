package com.commcrete.stardust.util

import com.commcrete.stardust.request_objects.RegisterUser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkedDeviceTest {

    private fun user(device: String?, linked: String?) =
        RegisterUser(displayName = "Olga Sahara", _appId = "11000018", _deviceId = device).apply { linkedDeviceId = linked }

    @Test
    fun `unpair puts the linked device back when the connected radio stood in for it`() {
        assertEquals("00000088", RegisteredUserUtils.deviceIdAfterUnpair(user(device = "0000032b", linked = "00000088")))
    }

    @Test
    fun `unpair clears the Device ID when linked to no device`() {
        assertEquals("", RegisteredUserUtils.deviceIdAfterUnpair(user(device = "0000032b", linked = "")))
    }

    @Test
    fun `unpair changes nothing when the radio was the linked device`() {
        assertNull(RegisteredUserUtils.deviceIdAfterUnpair(user(device = "00000088", linked = "00000088")))
        // IDs compare normalised, as stored identities do.
        assertNull(RegisteredUserUtils.deviceIdAfterUnpair(user(device = "0000032B", linked = "0000032b")))
    }

    @Test
    fun `a registration from before linking keeps today's behaviour`() {
        assertNull(RegisteredUserUtils.deviceIdAfterUnpair(user(device = "0000032b", linked = null)))
    }

    @Test
    fun `the radio-held warning skips the linked device only`() {
        val olga = user(device = "0000032b", linked = "00000088")

        assertTrue(RegisteredUserUtils.isLinkedDevice("00000088", olga))
        assertTrue(RegisteredUserUtils.isLinkedDevice("00000088 ", olga))
        assertFalse(RegisteredUserUtils.isLinkedDevice("0000032b", olga))
        assertFalse(RegisteredUserUtils.isLinkedDevice("00000088", user(device = "00000088", linked = "")))
        assertFalse(RegisteredUserUtils.isLinkedDevice("00000088", null))
    }

    @Test
    fun `the operator's other radios are theirs by name - no warning for them`() {
        assertTrue(RegisteredUserUtils.isOwnDeviceName("Olga Sahara_DEVICE", "Olga Sahara"))
        assertTrue(RegisteredUserUtils.isOwnDeviceName("olga sahara_device (2)", " Olga Sahara "))
        assertFalse(RegisteredUserUtils.isOwnDeviceName("Olga Sahara", "Olga Sahara"))
        assertFalse(RegisteredUserUtils.isOwnDeviceName("Olga Sahara_DEVICE x", "Olga Sahara"))
        assertFalse(RegisteredUserUtils.isOwnDeviceName("Olga Bittel", "Olga Sahara"))
        assertFalse(RegisteredUserUtils.isOwnDeviceName("_DEVICE", ""))
    }

    @Test
    fun `the linked Device ID is stored normalised`() {
        assertEquals("0000032b", user(device = null, linked = " 0000032B ").linkedDeviceId)
    }
}
