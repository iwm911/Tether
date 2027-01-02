package app.tether.core

import java.io.File

/** Files of one machine: read for the phone to show, and copied to and from it. */
interface RemoteFiles {
    /**
     * A local copy of [path] (absolute, or `~/` for the home folder). A copy read earlier is reused unless
     * [fresh]. Throws [FileTooBig] past [maxBytes], an IOException when the file can't be read.
     */
    suspend fun fetch(path: String, maxBytes: Long, fresh: Boolean = false): File

    /** Which of [paths] (absolute, or `~/`) are files on the machine. Throws when it can't be reached. */
    suspend fun existing(paths: Collection<String>): Set<String>

    /** Copies [path] to [dest], whatever its size. */
    suspend fun download(path: String, dest: File, onProgress: (Long, Long) -> Unit)

    /** Copies [source] to [path]. A file already there is refused unless [replace]. */
    suspend fun upload(source: File, path: String, replace: Boolean, onProgress: (Long, Long) -> Unit)
}

class FileTooBig(val size: Long, val max: Long) :
    RuntimeException("Too big to show here (${size / (1024 * 1024)} MB, the limit is ${max / (1024 * 1024)} MB)")
