package com.kryptsafe.crypto

import org.junit.Assert.*
import org.junit.Test

class VaultIndexTest {
    private val key = ByteArray(32) { it.toByte() }

    @Test fun sealOpenRoundTripKeepsFoldersAndMembership() {
        val idx = VaultIndex().withFolder(Folder("f1", "Trips ✈")).moved(listOf("a", "b"), "f1")
        val back = IndexCodec.open(IndexCodec.seal(idx, key), key)!!
        assertEquals(listOf(Folder("f1", "Trips ✈")), back.folders)
        assertEquals(mapOf("a" to "f1", "b" to "f1"), back.assign)
    }
    @Test fun wrongKeyOrTamperedBlobIsRejected() {
        val blob = IndexCodec.seal(VaultIndex().withFolder(Folder("f", "x")), key)
        assertNull(IndexCodec.open(blob, ByteArray(32) { 9 }))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertNull(IndexCodec.open(blob, key))
        assertNull(IndexCodec.open(byteArrayOf(1, 2, 3), key))
    }
    @Test fun sealedBytesRevealNoNames() {
        val blob = IndexCodec.seal(VaultIndex().withFolder(Folder("f", "SecretFolderName")), key)
        assertFalse(String(blob, Charsets.ISO_8859_1).contains("SecretFolderName"))
    }
    @Test fun deletingAFolderReturnsItsItemsToTheLibrary() {
        val idx = VaultIndex().withFolder(Folder("f1", "A")).withFolder(Folder("f2", "B")).moved(listOf("x", "y"), "f1").moved(listOf("z"), "f2")
        val after = idx.withoutFolder("f1")
        assertEquals(mapOf("z" to "f2"), after.assign)
        assertEquals(listOf("f2"), after.folders.map { it.id })
    }
    @Test fun movingToNullClearsAndPruneDropsGhosts() {
        val idx = VaultIndex().withFolder(Folder("f1", "A")).moved(listOf("x", "gone"), "f1").moved(listOf("x"), null)
        assertTrue(idx.assign.containsKey("gone")); assertFalse(idx.assign.containsKey("x"))
        assertTrue(idx.pruned(setOf("x")).assign.isEmpty())
    }
    @Test fun folderNamesAreUniqueIgnoringCase() {
        val idx = VaultIndex().withFolder(Folder("f1", "Work"))
        assertTrue(idx.nameTaken("work")); assertFalse(idx.nameTaken("work", exceptId = "f1")); assertFalse(idx.nameTaken("Home"))
    }
    @Test fun decodeRejectsGarbage() { assertNull(IndexCodec.decode(byteArrayOf(0, 0, 0, 9))); assertNull(IndexCodec.decode(ByteArray(0))) }
}
