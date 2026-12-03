package com.kryptsafe.crypto

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class BackupCodecTest {
    private val dek = ByteArray(32) { (it * 3).toByte() }
    private val pass = "correct horse battery".toCharArray()

    private fun tmp(): File = java.nio.file.Files.createTempDirectory("kvb").toFile()
    private fun backup(): ByteArray {
        installTestArgon()
        val d = tmp()
        val a = File(d, "a").apply { writeBytes(ByteArray(200_000) { it.toByte() }) }
        val b = File(d, "b").apply { writeBytes("hello".toByteArray()) }
        val out = ByteArrayOutputStream()
        BackupCodec.write(out, dek, pass, listOf(BackupCodec.Entry(1, "id-a", a), BackupCodec.Entry(3, "index", b)))
        return out.toByteArray()
    }

    @Test fun roundTrip() {
        val got = mutableMapOf<String, ByteArray>()
        BackupCodec.read(ByteArrayInputStream(backup()), pass, tmp()) { k, kind, id, f -> assertArrayEquals(dek, k); got["$kind:$id"] = f.readBytes() }
        assertEquals(setOf("1:id-a", "3:index"), got.keys)
        assertEquals(200_000, got["1:id-a"]!!.size)
        assertEquals("hello", String(got["3:index"]!!))
    }

    @Test fun wrongPassphraseRejected() {
        val b = backup()
        assertThrows(WrongPinException::class.java) { BackupCodec.read(ByteArrayInputStream(b), "wrong passphrase!!".toCharArray(), tmp()) { _, _, _, _ -> } }
    }

    @Test fun truncationAndTamperDetected() {
        val b = backup()
        assertThrows(BackupFormatException::class.java) { BackupCodec.read(ByteArrayInputStream(b.copyOf(b.size - 40)), pass, tmp()) { _, _, _, _ -> } }
        val bad = b.copyOf().also { it[it.size - 5] = (it[it.size - 5] + 1).toByte() }
        assertThrows(BackupFormatException::class.java) { BackupCodec.read(ByteArrayInputStream(bad), pass, tmp()) { _, _, _, _ -> } }
        assertThrows(BackupFormatException::class.java) { BackupCodec.read(ByteArrayInputStream("nope".toByteArray()), pass, tmp()) { _, _, _, _ -> } }
    }

    @Test fun passphraseRules() {
        assertNotNull(BackupCodec.passphraseProblem("short".toCharArray()))
        assertNotNull(BackupCodec.passphraseProblem("aaaaaaaaaaaaaaaa".toCharArray()))
        assertNull(BackupCodec.passphraseProblem("Violet-Harbor-42".toCharArray()))
    }
}
