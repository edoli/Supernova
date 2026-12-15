package com.supernova.agent

import eu.darken.porter.manager.adb.AdbMessage
import eu.darken.porter.manager.adb.AdbProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PorterTest {
    @Test fun portIsOptionalAndNeverAcceptsAnAddressOrCommand() {
        assertNull(parsePort(""))
        assertEquals(1024, parsePort("1024"))
        assertEquals(65535, parsePort("65535"))
        listOf("0", "-1", "1023", "65536", "999999", "localhost:5555", "5555;id", " 3456").forEach {
            assertThrows(IllegalArgumentException::class.java) { parsePort(it) }
        }
    }

    @Test fun adbFramesRejectCorruptedPayloadAndHeader() {
        val data = byteArrayOf(1, 2, 3)
        val frame = AdbMessage(AdbProtocol.A_WRTE, 1, 2, data)
        frame.validateOrThrow()
        assertEquals(AdbMessage.HEADER_LENGTH + data.size, frame.toByteArray().size)
        val badMagic = AdbMessage(frame.command, 1, 2, data.size, frame.data_crc32, 0, data)
        assertThrows(IllegalArgumentException::class.java) { badMagic.validateOrThrow() }
        data[0] = 0
        assertThrows(IllegalArgumentException::class.java) { frame.validateOrThrow() }
    }
}
