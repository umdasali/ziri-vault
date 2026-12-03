package com.kryptsafe.crypto

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class BackupFormatException(msg: String) : Exception(msg)

/**
 * Backup container (.kvb). The vault's files are already AES-256-GCM encrypted, so the backup stores them as they are,
 * together with the vault's master key wrapped (Argon2id + AES-GCM) under a separate backup passphrase.
 * Nothing in the container is readable without that passphrase, and a closing HMAC detects a truncated or edited file.
 *
 * Layout: "KVB1" | int bundleLen | bundle | entries... | 0 | 32-byte HMAC
 * entry:  kind(1=item 2=thumb 3=index) | UTF id | long length | bytes
 */
object BackupCodec {
    private val MAGIC = "KVB1".toByteArray()
    const val KIND_ITEM = 1
    const val KIND_THUMB = 2
    const val KIND_INDEX = 3
    const val MIN_PASSPHRASE = 12

    class Entry(val kind: Int, val id: String, val file: File)

    /** Backup passphrase rule: long enough, and not trivially repetitive. Null when acceptable. */
    fun passphraseProblem(p: CharArray): String? = when {
        p.size < MIN_PASSPHRASE -> "Use at least $MIN_PASSPHRASE characters."
        p.toSet().size < 5 -> "That is too repetitive. Use a longer, more varied passphrase."
        else -> null
    }

    private fun macKey(dek: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(dek, "HmacSHA256")); doFinal("kryptsafe-backup-v1".toByteArray())
    }

    private fun newMac(dek: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(macKey(dek), "HmacSHA256")) }

    private fun Mac.record(kind: Int, id: String, len: Long) {
        update(kind.toByte()); update(id.toByteArray()); update(0); update(java.nio.ByteBuffer.allocate(8).putLong(len).array())
    }

    fun write(out: OutputStream, dek: ByteArray, passphrase: CharArray, entries: List<Entry>, progress: (Int) -> Unit = {}) {
        val bundle = KeyManager.wrapDek(dek, passphrase)
        val d = DataOutputStream(out)
        d.write(MAGIC); d.writeInt(bundle.size); d.write(bundle)
        val mac = newMac(dek)
        entries.forEachIndexed { i, e ->
            val len = e.file.length()
            mac.record(e.kind, e.id, len)
            d.writeByte(e.kind); d.writeUTF(e.id); d.writeLong(len)
            e.file.inputStream().buffered().use { it.copyTo(d, 64 * 1024) }
            progress(i + 1)
        }
        d.writeByte(0); d.write(mac.doFinal()); d.flush()
    }

    /**
     * Unlocks the backup with [passphrase] and streams each entry to [handle] as a temp file in [tmpDir] (deleted afterwards).
     * Throws WrongPinException for a wrong passphrase, BackupFormatException for a damaged or incomplete file.
     */
    fun read(input: InputStream, passphrase: CharArray, tmpDir: File, handle: (dek: ByteArray, kind: Int, id: String, file: File) -> Unit) {
        val d = DataInputStream(input.buffered())
        val magic = ByteArray(4)
        try { d.readFully(magic) } catch (e: java.io.EOFException) { throw BackupFormatException("Not a KryptSafe backup") }
        if (!magic.contentEquals(MAGIC)) throw BackupFormatException("Not a KryptSafe backup")
        val blen = d.readInt()
        if (blen !in 1..4096) throw BackupFormatException("Damaged backup")
        val bundle = ByteArray(blen).also(d::readFully)
        val dek = KeyManager.unlock(passphrase, bundle) // WrongPinException on a wrong passphrase
        try {
            val mac = newMac(dek)
            tmpDir.mkdirs()
            try {
                while (true) {
                    val kind = d.readUnsignedByte()
                    if (kind == 0) {
                        val got = ByteArray(32).also(d::readFully)
                        if (!MessageDigest.isEqual(got, mac.doFinal())) throw BackupFormatException("Backup is damaged or has been changed")
                        return
                    }
                    val id = d.readUTF()
                    val len = d.readLong()
                    if (kind !in 1..3 || len < 0 || id.length > 100 || id.any { it == '/' || it == '\\' || it == '.' }) throw BackupFormatException("Damaged backup")
                    mac.record(kind, id, len)
                    val tmp = File(tmpDir, "restore-${System.nanoTime()}.tmp")
                    try {
                        tmp.outputStream().buffered().use { o ->
                            var left = len; val buf = ByteArray(64 * 1024)
                            while (left > 0) {
                                val n = d.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                                if (n < 0) throw BackupFormatException("Backup is incomplete")
                                o.write(buf, 0, n); left -= n
                            }
                        }
                        handle(dek, kind, id, tmp)
                    } finally { tmp.delete() }
                }
            } catch (e: java.io.EOFException) { throw BackupFormatException("Backup is incomplete") }
        } finally { dek.fill(0) }
    }
}
