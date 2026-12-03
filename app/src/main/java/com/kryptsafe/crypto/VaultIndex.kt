package com.kryptsafe.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class Folder(val id: String, val name: String)

/**
 * Which folder each vault item sits in. Kept in ONE small encrypted file next to the items, so folder names and
 * membership are never visible, and moving an item between folders doesn't touch the (large) encrypted item file.
 */
class VaultIndex(val folders: List<Folder> = emptyList(), val assign: Map<String, String> = emptyMap()) {
    fun withFolder(f: Folder) = VaultIndex(folders + f, assign)
    fun renamed(id: String, name: String) = VaultIndex(folders.map { if (it.id == id) it.copy(name = name) else it }, assign)
    /** Deleting a folder never deletes items: they go back to the main library. */
    fun withoutFolder(id: String) = VaultIndex(folders.filterNot { it.id == id }, assign.filterValues { it != id })
    /** [folderId] null = back to the main library. */
    fun moved(itemIds: Collection<String>, folderId: String?): VaultIndex {
        val m = assign.toMutableMap()
        itemIds.forEach { if (folderId == null) m.remove(it) else m[it] = folderId }
        return VaultIndex(folders, m)
    }
    /** Drops entries for items that no longer exist and assignments to folders that no longer exist. */
    fun pruned(validItemIds: Set<String>): VaultIndex {
        val ids = folders.map { it.id }.toSet()
        return VaultIndex(folders, assign.filter { (item, folder) -> item in validItemIds && folder in ids })
    }
    fun nameTaken(name: String, exceptId: String? = null) = folders.any { it.id != exceptId && it.name.equals(name, ignoreCase = true) }

    companion object { const val MAX_NAME = 40; const val MAX_FOLDERS = 200 }
}

object IndexCodec {
    private const val VERSION = 1
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'S'.code.toByte(), 'I'.code.toByte(), '1'.code.toByte())
    private val rng = SecureRandom()

    fun encode(i: VaultIndex): ByteArray = ByteArrayOutputStream().also { out ->
        DataOutputStream(out).apply {
            writeInt(VERSION)
            writeInt(i.folders.size); i.folders.forEach { writeUTF(it.id); writeUTF(it.name) }
            writeInt(i.assign.size); i.assign.forEach { (item, folder) -> writeUTF(item); writeUTF(folder) }
        }
    }.toByteArray()

    /** Null for anything malformed. Never throws. */
    fun decode(bytes: ByteArray): VaultIndex? = runCatching {
        DataInputStream(ByteArrayInputStream(bytes)).run {
            if (readInt() != VERSION) return null
            val nf = readInt(); if (nf !in 0..VaultIndex.MAX_FOLDERS) return null
            val folders = List(nf) { Folder(readUTF(), readUTF()) }
            val na = readInt(); if (na !in 0..1_000_000) return null
            val assign = buildMap { repeat(na) { put(readUTF(), readUTF()) } }
            VaultIndex(folders, assign)
        }
    }.getOrNull()

    private fun key(masterKey: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(masterKey, "HmacSHA256")) }
        return SecretKeySpec(mac.doFinal("kryptsafe-index-v1".toByteArray()), "AES")
    }

    /** MAGIC | nonce[12] | AES-256-GCM(index). A fresh random nonce each save. */
    fun seal(i: VaultIndex, masterKey: ByteArray): ByteArray {
        val nonce = ByteArray(12).also(rng::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(masterKey), GCMParameterSpec(128, nonce)); updateAAD(MAGIC) }
        return MAGIC + nonce + c.doFinal(encode(i))
    }

    /** Null if the blob is damaged or was sealed with a different key. */
    fun open(blob: ByteArray, masterKey: ByteArray): VaultIndex? {
        if (blob.size < MAGIC.size + 12 + 16 || !blob.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        return try {
            val nonce = blob.copyOfRange(4, 16)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(masterKey), GCMParameterSpec(128, nonce)); updateAAD(MAGIC) }
            decode(c.doFinal(blob.copyOfRange(16, blob.size)))
        } catch (e: GeneralSecurityException) { null }
    }
}
