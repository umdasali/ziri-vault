package com.kryptsafe.vault

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.kryptsafe.crypto.CredentialKind
import com.kryptsafe.crypto.KeyManager
import com.kryptsafe.crypto.LockoutPolicy
import com.kryptsafe.crypto.WrongPinException
import com.kryptsafe.security.BiometricHelper
import java.io.File

/** In-memory session. The master key exists only while the vault is unlocked. */
object Session {
    @Volatile var masterKey: ByteArray? = null
        private set
    /** Folder holding the open vault's files (the main vault, or the hidden one). */
    @Volatile var dir: File? = null
        private set
    /** True while the hidden vault is open. Used only to adapt Settings; never shown to the user as a label. */
    @Volatile var hidden: Boolean = false
        private set
    val isUnlocked get() = masterKey != null
    fun open(key: ByteArray, dir: File, hidden: Boolean = false) { masterKey = key; this.dir = dir; this.hidden = hidden }
    fun lock() { masterKey?.fill(0); masterKey = null; dir = null; hidden = false; ThumbCache.clear() }
}

/** A vault's key file lives in its own folder together with its items. */
class VaultSlot(val dir: File) {
    val keyFile get() = File(dir, "keys.bin")
    val exists get() = keyFile.exists()
}

/** The chosen credential is already in use by the other vault, so it couldn't tell them apart. */
class CredentialClashException : Exception("Credential not allowed")

class LockedOutException(val remainingMs: Long) : Exception("Too many attempts")
/** Thrown after the opt-in "erase after N wrong attempts" limit is hit. By then everything is already destroyed. */
class VaultWipedException : Exception("Vault erased after too many wrong attempts")

class VaultStore(private val context: Context) {
    private val dir = File(context.filesDir, "vault").apply { mkdirs() }
    private val primary = VaultSlot(dir)
    /** Optional second vault, opened by a different credential. Nothing in the UI tells the two apart. */
    private val hiddenSlot = VaultSlot(File(dir, "hidden"))
    private val activeSlot get() = if (Session.hidden) hiddenSlot else primary
    private val bioFile = File(dir, "bio.bin")
    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val elapsed = { SystemClock.elapsedRealtime() }
    private val boot = { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toLong() }
    private val lockout = LockoutPolicy(SecureLockoutStorage(File(dir, "lock.bin"), elapsed, boot), elapsed, boot)

    /** 0 = lock as soon as the app leaves the foreground (default, most secure). */
    var autoLockMs: Long
        get() = settings.getLong("autolock_ms", 0L)
        set(v) { settings.edit().putLong("autolock_ms", v).apply() }

    /** What the user unlocks with. Not secret (it only decides which keypad/field to show). */
    var credentialKind: CredentialKind
        get() = CredentialKind.fromId(settings.getInt("cred_kind", CredentialKind.PIN6.id))
        private set(v) { settings.edit().putInt("cred_kind", v.id).commit() } // synchronous: must hit disk before we move on

    /** After a successful unlock with a different keypad than recorded (e.g. a crash between two writes), repair the record. */
    fun correctKind(k: CredentialKind) { if (k != credentialKind) credentialKind = k }

    /** 0 = never. Otherwise the vault is destroyed after this many wrong attempts in a row. Opt-in, off by default. */
    var wipeAfter: Int
        get() = settings.getInt("wipe_after", 0)
        set(v) { settings.edit().putInt("wipe_after", v).apply() }

    val isSetUp get() = primary.exists
    val hasHiddenVault get() = hiddenSlot.exists
    /** Biometric unlock opens the main vault only. */
    fun openMainWithKey(key: ByteArray) = Session.open(key, primary.dir)
    val biometricEnabled get() = bioFile.exists()

    fun setUp(secret: CharArray, kind: CredentialKind) {
        check(!isSetUp) { "A vault already exists" } // never overwrite existing keys
        val c = KeyManager.create(secret)
        writeBundle(primary, c.bundle)
        credentialKind = kind
        clearFailures()
        Session.open(c.dek, primary.dir)
    }

    private fun checkNotLockedOut() {
        val wait = lockout.remainingMs()
        if (wait > 0) throw LockedOutException(wait)
    }
    private fun clearFailures() = lockout.clear()

    /** Records a wrong attempt. If the opt-in erase limit is reached, destroys the vault and throws instead. */
    private fun failure(e: WrongPinException): Nothing {
        lockout.recordFailure()
        if (wipeAfter > 0 && lockout.failures() >= wipeAfter) { wipeAll(); throw VaultWipedException() }
        throw e
    }

    /** How many more wrong attempts until the vault is erased, or null if that option is off. */
    fun attemptsLeftBeforeWipe(): Int? = wipeAfter.takeIf { it > 0 }?.let { maxOf(0, it - lockout.failures()) }

    /** Reads the key bundle, removing the device-bound layer. A legacy PIN-only file is bound to this phone on first read. */
    private fun readBundle(slot: VaultSlot = activeSlot): ByteArray {
        val raw = slot.keyFile.readBytes()
        if (DeviceKey.isWrapped(raw)) return DeviceKey.unwrap(raw)
        writeBundle(slot, raw)
        return raw
    }

    /** Wraps with the device key and swaps the file in atomically, so a crash can't leave the vault without a key file. */
    private fun writeBundle(slot: VaultSlot, plain: ByteArray) {
        val wrapped = DeviceKey.wrap(plain)
        slot.dir.mkdirs()
        val tmp = File(slot.dir, "keys.bin.tmp")
        tmp.writeBytes(wrapped)
        if (!tmp.renameTo(slot.keyFile)) { slot.keyFile.writeBytes(wrapped); tmp.delete() }
        slot.keyFile.setLastModified(0) // don't leak when the vault was created or the PIN last changed
    }

    /** Throws WrongPinException / LockedOutException / VaultWipedException. */
    fun unlockWithPin(pin: CharArray) {
        checkNotLockedOut()
        val mainBundle = readBundle(primary)
        // A wrong credential counts as ONE failure whether or not a hidden vault exists.
        val (dek, slot) = try { KeyManager.unlock(pin, mainBundle) to primary } catch (e: WrongPinException) {
            val h = if (hiddenSlot.exists) runCatching { KeyManager.unlock(pin, readBundle(hiddenSlot)) }.getOrNull() else null
            if (h != null) h to hiddenSlot else failure(e)
        }
        Session.open(dek, slot.dir, hidden = slot === hiddenSlot)
        clearFailures()
        // Silent upgrade: vaults made with an older (weaker) work factor are re-wrapped now that we know the PIN.
        val bundle = if (slot === primary) mainBundle else readBundle(hiddenSlot)
        if (!KeyManager.isCurrent(bundle))
            runCatching { writeBundle(slot, KeyManager.changePin(pin, pin, bundle)) }
                .onSuccess { android.util.Log.i("KryptSafe", "Key stretching upgraded to Argon2id") }
    }

    /** Checks a credential without opening a session (used before sensitive changes). Same rules as unlocking. */
    fun verifyPin(pin: CharArray) {
        checkNotLockedOut()
        try { KeyManager.unlock(pin, readBundle(activeSlot)).fill(0) } catch (e: WrongPinException) { failure(e) }
        clearFailures()
    }

    /**
     * Re-wraps the master key under a new PIN/passphrase (possibly of a different kind). Files are NOT re-encrypted, so
     * this is instant regardless of vault size, and biometric unlock keeps working (same master key).
     */
    fun changeCredential(old: CharArray, new: CharArray, newKind: CredentialKind) {
        checkNotLockedOut()
        val slot = activeSlot
        val updated = try { KeyManager.changePin(old, new, readBundle(slot)) } catch (e: WrongPinException) { failure(e) }
        // The two vaults must never share a credential, or the second one could not be reached.
        val other = if (slot === primary) hiddenSlot else primary
        if (other.exists && opensBundle(new, other)) throw CredentialClashException()
        clearFailures()
        writeBundle(slot, updated)
        if (slot === primary) credentialKind = newKind
    }

    private fun opensBundle(secret: CharArray, slot: VaultSlot): Boolean =
        runCatching { KeyManager.unlock(secret, readBundle(slot)).also { it.fill(0) } }.isSuccess

    /** Creates the hidden vault, opened by [secret] (which must differ from the main vault's). Main vault only. */
    fun createHiddenVault(secret: CharArray) {
        check(Session.isUnlocked && !Session.hidden) { "Only from the main vault" }
        if (opensBundle(secret, primary)) throw CredentialClashException()
        val c = KeyManager.create(secret)
        try { writeBundle(hiddenSlot, c.bundle) } finally { c.dek.fill(0) }
    }

    /** Permanently removes the hidden vault and everything in it. Main vault only. */
    fun deleteHiddenVault() {
        check(Session.isUnlocked && !Session.hidden) { "Only from the main vault" }
        hiddenSlot.dir.deleteRecursively()
    }

    /**
     * Crypto-erase: destroys the key file, both Keystore keys and every vault file. Even if some flash blocks survive,
     * the ciphertext can no longer be decrypted because the keys are gone.
     */
    fun wipeAll() {
        Session.lock()
        File(dir, "items").deleteRecursively()
        File(dir, "thumbs").deleteRecursively()
        dir.listFiles()?.forEach { it.deleteRecursively() }
        settings.edit().clear().apply()
        DeviceKey.delete()
        BiometricHelper.deleteKey()
        dir.mkdirs()
    }

    fun failedAttempts() = lockout.failures()
    fun lockoutRemainingMs() = lockout.remainingMs()

    fun readBio(): ByteArray? = bioFile.takeIf { it.exists() }?.readBytes()
    fun writeBio(data: ByteArray) = bioFile.writeBytes(data)
    fun clearBio() { bioFile.delete() }
}
