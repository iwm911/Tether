package app.tether.remote

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import app.tether.core.RemoteFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** The copy going on ([error] null), or the last one when it failed. [total] is 0 until known. */
data class Transfer(val label: String, val done: Long = 0, val total: Long = 0, val error: String? = null) {
    val running: Boolean get() = error == null
}

/** A document picked on the phone and the name it gets on the machine. */
data class UploadFile(val uri: Uri, val name: String)

/**
 * Copies files between the phone and a machine, one job at a time, outside any screen: closing the file
 * browser doesn't stop it. Files pass through the app's cache, so a picked document is read once and a
 * half-downloaded file never lands where the user saved it.
 */
class FileTransfers(private val app: Context, private val scope: CoroutineScope) {
    private val _current = MutableStateFlow<Transfer?>(null)
    val current: StateFlow<Transfer?> = _current.asStateFlow()

    private val _uploads = MutableStateFlow(0)
    /** Counts files that arrived on a machine, so an open folder knows to list itself again. */
    val uploads: StateFlow<Int> = _uploads.asStateFlow()

    private var job: Job? = null

    /** Saves [path] of the machine to [to], a document the user just created. */
    fun download(files: RemoteFiles, path: String, to: Uri) {
        val name = path.substringAfterLast('/')
        val started = start("Downloading $name") {
            try {
                withTemp { tmp ->
                    files.download(path, tmp, progress("Downloading $name"))
                    coroutineContext.ensureActive()
                    val out = app.contentResolver.openOutputStream(to, "wt") ?: throw IOException("Couldn't write the file on the phone")
                    out.use { o -> tmp.inputStream().use { it.copyTo(o) } }
                }
            } catch (e: Throwable) {
                withContext(NonCancellable) { deleteIfEmpty(to) }
                throw e
            }
            "Saved $name"
        }
        if (!started) scope.launch(Dispatchers.IO) { deleteIfEmpty(to) }
    }

    /** Copies [picked] into the folder [dir] of the machine. */
    fun upload(files: RemoteFiles, dir: String, picked: List<UploadFile>, replace: Boolean) {
        if (picked.isEmpty()) return
        start("Uploading ${picked[0].name}") {
            picked.forEachIndexed { i, f ->
                val label = "Uploading ${f.name}" + if (picked.size > 1) " (${i + 1} of ${picked.size})" else ""
                _current.value = Transfer(label)
                withTemp { tmp ->
                    val input = app.contentResolver.openInputStream(f.uri) ?: throw IOException("Couldn't read ${f.name} on the phone")
                    input.use { s -> tmp.outputStream().use { s.copyTo(it) } }
                    coroutineContext.ensureActive()
                    files.upload(tmp, UploadNames.join(dir, f.name), replace, progress(label))
                }
                _uploads.update { it + 1 }
            }
            if (picked.size == 1) "Uploaded ${picked[0].name}" else "Uploaded ${picked.size} files"
        }
    }

    fun cancel() { job?.cancel() }

    /** Closes the message of a failed copy. */
    fun dismiss() { _current.update { if (it?.running == true) it else null } }

    /** The name the phone shows for [uri], safe as a file name on the machine. */
    fun nameOf(uri: Uri): String {
        val shown = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return UploadNames.safe(shown ?: uri.lastPathSegment.orEmpty())
    }

    /** False when a copy is already going on. */
    @Synchronized
    private fun start(label: String, block: suspend () -> String): Boolean {
        if (job?.isCompleted == false) return false
        _current.value = Transfer(label)
        job = scope.launch(Dispatchers.IO) {
            File(app.cacheDir, "transfers").deleteRecursively() // left by a run the system killed
            val done = try {
                block()
            } catch (e: Throwable) {
                // The SSH library reports an interrupted read or write as an error of its own: a cancel is a cancel.
                if (e is CancellationException || !isActive) {
                    _current.value = null
                    return@launch
                }
                _current.update { Transfer(it?.label ?: label, error = e.message?.takeIf { m -> m.isNotBlank() } ?: "Something went wrong") }
                return@launch
            }
            _current.value = null
            withContext(Dispatchers.Main) { Toast.makeText(app, done, Toast.LENGTH_SHORT).show() }
        }
        return true
    }

    private suspend fun progress(label: String): (Long, Long) -> Unit {
        val context = coroutineContext
        return { done, total ->
            // Interrupting the thread doesn't always reach the SSH library: stop between two chunks.
            context.ensureActive()
            _current.value = Transfer(label, done, total)
        }
    }

    private suspend fun withTemp(block: suspend (File) -> Unit) {
        val dir = File(app.cacheDir, "transfers").apply { mkdirs() }
        val tmp = File(dir, UUID.randomUUID().toString())
        try {
            block(tmp)
        } finally {
            tmp.delete()
            File(dir, tmp.name + ".part").delete()
        }
    }

    /** The picker creates the document before the download: don't leave an empty one behind. */
    private fun deleteIfEmpty(uri: Uri) {
        runCatching {
            val size = app.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            if (size == 0L) DocumentsContract.deleteDocument(app.contentResolver, uri)
        }
    }
}

/** Names of uploaded files. Pure, so it is unit-testable. */
object UploadNames {
    /** [raw], given by another app, as a plain file name: no folders, no control characters. */
    fun safe(raw: String): String {
        val name = raw.replace('\\', '/').trimEnd('/').substringAfterLast('/').filterNot { it.isISOControl() }.trim()
        return if (name.isEmpty() || name == "." || name == "..") "upload" else name
    }

    fun join(dir: String, name: String): String = dir.trimEnd('/') + "/" + name

    /** `report.pdf` → `report (1).pdf`; `.env` → `.env (1)`; `a.tar.gz` → `a (1).tar.gz`. */
    fun numbered(name: String, n: Int): String {
        val tar = name.lowercase().lastIndexOf(".tar.")
        val dot = if (tar > 0) tar else name.lastIndexOf('.')
        return if (dot <= 0) "$name ($n)" else "${name.substring(0, dot)} ($n)${name.substring(dot)}"
    }

    /** [names] changed where needed so that none is [taken] and no two are the same. */
    suspend fun free(names: List<String>, taken: suspend (Collection<String>) -> Set<String>): List<String> {
        val out = names.toMutableList()
        val used = HashSet<String>()
        var open = names.indices.toList()
        var n = 0
        while (open.isNotEmpty()) {
            if (n > 0) for (i in open) out[i] = numbered(names[i], n)
            val busy = taken(open.map { out[it] })
            open = open.filterNot { i -> out[i] !in busy && used.add(out[i]) }
            n++
        }
        return out
    }
}
