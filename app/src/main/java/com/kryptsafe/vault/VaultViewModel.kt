package com.kryptsafe.vault

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.documentfile.provider.DocumentFile
import com.kryptsafe.crypto.Folder
import com.kryptsafe.crypto.VaultIndex
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VaultViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = VaultRepository(app)

    var items by mutableStateOf<List<VaultItem>>(emptyList()); private set
    var busyMessage by mutableStateOf<String?>(null); private set
    var message by mutableStateOf<String?>(null)
    /** Originals that were imported successfully and can be offered for deletion. */
    var deletable by mutableStateOf<List<Uri>>(emptyList())

    // ---- folders (names + membership live in one encrypted index file) ----
    var folders by mutableStateOf<List<Folder>>(emptyList()); private set
    var assign by mutableStateOf<Map<String, String>>(emptyMap()); private set
    /** Folder currently being viewed (null = everything). New imports go into it. */
    var currentFolder by mutableStateOf<String?>(null)
    private var index = VaultIndex()
    private val indexLock = Any()

    private fun publish(i: VaultIndex) { index = i; folders = i.folders; assign = i.assign }

    /** True once the index has been read from disk this session; after that the in-memory copy is the source of truth. */
    private var indexLoaded = false

    private fun updateIndex(change: (VaultIndex) -> VaultIndex) {
        synchronized(indexLock) { publish(change(index)) }
        // Always persist the newest state, so overlapping saves can never write an older copy last.
        viewModelScope.launch(Dispatchers.IO) { runCatching { synchronized(indexLock) { repo.saveIndex(index) } } }
    }

    /** Returns a user-facing reason the name can't be used, or null if it can. */
    fun folderNameProblem(raw: String, exceptId: String? = null): String? {
        val n = raw.trim()
        return when {
            n.isEmpty() -> "Give the folder a name."
            n.length > VaultIndex.MAX_NAME -> "Use ${VaultIndex.MAX_NAME} characters or fewer."
            index.nameTaken(n, exceptId) -> "You already have a folder with that name."
            exceptId == null && index.folders.size >= VaultIndex.MAX_FOLDERS -> "That's the maximum number of folders."
            else -> null
        }
    }

    /** Creates a folder and returns its id, or null if the name isn't acceptable. */
    fun createFolder(raw: String): String? {
        if (folderNameProblem(raw) != null) return null
        val f = Folder(java.util.UUID.randomUUID().toString(), raw.trim())
        updateIndex { it.withFolder(f) }
        return f.id
    }
    fun renameFolder(id: String, raw: String) { if (folderNameProblem(raw, id) == null) updateIndex { it.renamed(id, raw.trim()) } }
    fun deleteFolder(id: String) { if (currentFolder == id) currentFolder = null; updateIndex { it.withoutFolder(id) } }
    fun moveItems(ids: Collection<String>, folderId: String?) = updateIndex { it.moved(ids, folderId) }

    fun refresh() = viewModelScope.launch {
        val needLoad = !indexLoaded
        val (list, idx) = withContext(Dispatchers.IO) {
            val l = runCatching { repo.list() }.getOrDefault(emptyList())
            l to (if (needLoad) runCatching { repo.loadIndex() }.getOrDefault(VaultIndex()) else null)
        }
        items = list
        if (idx != null) { indexLoaded = true; synchronized(indexLock) { publish(idx) } }
        synchronized(indexLock) { publish(index.pruned(list.map { it.id }.toSet())) }
        if (currentFolder != null && folders.none { it.id == currentFolder }) currentFolder = null
    }

    fun clear() { items = emptyList(); deletable = emptyList(); synchronized(indexLock) { publish(VaultIndex()) }; indexLoaded = false; currentFolder = null }

    fun import(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (!Session.isUnlocked) { message = "The vault was locked while you were choosing files. Unlock it and try again."; return }
        viewModelScope.launch {
            val ok = mutableListOf<Uri>(); val newIds = mutableListOf<String>(); var failed = 0
            withContext(Dispatchers.IO) {
                uris.forEachIndexed { i, u ->
                    if (!Session.isUnlocked) { failed += uris.size - i; return@withContext } // locked mid-import: stop, don't spam errors
                    busyMessage = "Encrypting ${i + 1} of ${uris.size}…"
                    runCatching { repo.import(u) }.onSuccess { ok += u; newIds += it.id }.onFailure { failed++ }
                }
            }
            busyMessage = null
            currentFolder?.let { f -> if (newIds.isNotEmpty() && folders.any { it.id == f }) updateIndex { it.moved(newIds, f) } }
            message = if (failed == 0) "Encrypted ${ok.size} file(s)" else "Encrypted ${ok.size}, $failed failed"
            deletable = ok
            refresh()
        }
    }

    fun backupTo(uri: Uri, passphrase: CharArray) = viewModelScope.launch {
        busyMessage = "Creating backup…"
        val res = withContext(Dispatchers.IO) {
            runCatching {
                val out = getApplication<Application>().contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write there")
                out.buffered().use { repo.backup(it, passphrase) { d, n -> busyMessage = "Backing up $d of $n…" } }
            }
        }
        passphrase.fill('0')
        busyMessage = null
        message = res.fold({ "Backup saved ($it items). Keep the passphrase safe — it can't be recovered." }, { "Backup failed. Nothing usable was saved." })
        if (res.isFailure) runCatching { androidx.documentfile.provider.DocumentFile.fromSingleUri(getApplication(), uri)?.delete() }
    }

    fun restoreFrom(uri: Uri, passphrase: CharArray) = viewModelScope.launch {
        busyMessage = "Restoring…"
        val res = withContext(Dispatchers.IO) {
            runCatching {
                val inp = getApplication<Application>().contentResolver.openInputStream(uri) ?: error("Cannot open that file")
                inp.use { repo.restore(it, passphrase) { n -> busyMessage = "Restored $n item(s)…" } }
            }
        }
        passphrase.fill('0')
        val r = res.getOrNull()
        if (r != null) {
            // Bring folders across: same-named folders merge, others are added.
            r.index?.let { bi ->
                updateIndex { cur ->
                    var next = cur; val fmap = mutableMapOf<String, String>()
                    bi.folders.forEach { f ->
                        val existing = next.folders.firstOrNull { it.name.equals(f.name, true) }
                        if (existing != null) fmap[f.id] = existing.id
                        else if (next.folders.size < VaultIndex.MAX_FOLDERS) { val nf = Folder(java.util.UUID.randomUUID().toString(), f.name); next = next.withFolder(nf); fmap[f.id] = nf.id }
                    }
                    bi.assign.forEach { (item, folder) -> val ni = r.idMap[item]; val nf = fmap[folder]; if (ni != null && nf != null) next = next.moved(listOf(ni), nf) }
                    next
                }
            }
        }
        busyMessage = null
        message = when (val e = res.exceptionOrNull()) {
            null -> "Restored ${r!!.count} item(s)"
            is com.kryptsafe.crypto.WrongPinException -> "Wrong backup passphrase"
            is com.kryptsafe.crypto.BackupFormatException -> (e.message ?: "Not a valid backup") + (if ((r?.count ?: 0) > 0) "" else "")
            else -> "Restore failed"
        }
        refresh()
    }

    fun delete(ids: Collection<String>) = viewModelScope.launch {
        withContext(Dispatchers.IO) { ids.forEach(repo::delete) }
        updateIndex { it.pruned(items.map { i -> i.id }.toSet() - ids.toSet()) }
        refresh()
    }

    fun export(ids: Collection<String>, tree: Uri) = viewModelScope.launch {
        var done = 0
        withContext(Dispatchers.IO) {
            val dir = DocumentFile.fromTreeUri(getApplication(), tree) ?: return@withContext
            ids.forEachIndexed { i, id ->
                busyMessage = "Restoring ${i + 1} of ${ids.size}…"
                val item = items.firstOrNull { it.id == id } ?: return@forEachIndexed
                var out: androidx.documentfile.provider.DocumentFile? = null
                runCatching {
                    out = dir.createFile(item.meta.mime, item.meta.name) ?: error("create failed")
                    getApplication<Application>().contentResolver.openOutputStream(out!!.uri)!!.use { repo.exportTo(id, it) }
                    done++
                }.onFailure { runCatching { out?.delete() } } // never leave a half-written plaintext file behind
            }
        }
        busyMessage = null
        message = "Restored $done of ${ids.size} file(s)"
    }

    /** Fallback deletion for API < 30 or when the system delete dialog can't be used. */
    fun deleteOriginalsDirectly(uris: List<Uri>): Int {
        val cr = getApplication<Application>().contentResolver
        return uris.count { u ->
            runCatching { DocumentsContract.deleteDocument(cr, u) }.getOrDefault(false) ||
                runCatching { cr.delete(u, null, null) > 0 }.getOrDefault(false)
        }
    }

    fun thumbnail(id: String) = repo.thumbnail(id)
    fun openReader(id: String) = repo.openReader(id)
    fun itemFile(id: String) = repo.itemFileFor(id)
}
