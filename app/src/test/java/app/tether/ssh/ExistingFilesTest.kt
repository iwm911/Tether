package app.tether.ssh

import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class ExistingFilesTest {
    private val files = mapOf("/home/me/README.md" to true, "/home/me/docs" to false)

    private fun stat(path: String): Boolean? {
        if (path.startsWith("/root/")) throw SFTPException(Response.StatusCode.PERMISSION_DENIED, "Permission denied")
        return files[path]
    }

    @Test
    fun onlyFilesThatExistAreFound() {
        val got = existingFiles("/home/me", listOf("/home/me/README.md", "~/README.md", "/home/me/docs", "/home/me/gone.md"), ::stat)
        assertEquals(setOf("/home/me/README.md", "~/README.md"), got)
    }

    @Test
    fun aRefusedPathDoesNotHideTheOthers() {
        val got = existingFiles("/home/me", listOf("/root/notes.md", "/home/me/README.md"), ::stat)
        assertEquals(setOf("/home/me/README.md"), got)
    }

    @Test(expected = IOException::class)
    fun aLostLinkStillFails() {
        existingFiles("/home/me", listOf("/home/me/README.md")) { throw IOException("connection reset") }
    }

    @Test(expected = SFTPException::class)
    fun aLinkLostMidRequestStillFails() {
        // How sshj delivers a dead transport to a pending request.
        existingFiles("/home/me", listOf("/home/me/README.md")) { throw SFTPException(IOException("connection reset")) }
    }
}
