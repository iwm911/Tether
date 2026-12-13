package app.tether.remote

import app.tether.core.Backends
import app.tether.core.SessionPending
import app.tether.core.SessionState
import app.tether.ui.newagent.otherModelChoices
import app.tether.core.ModelOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** opencode sessions as the helper sends them (`backend: "opencode"`), and the bits of the app that tell them apart. */
class OpencodeSessionTest {

    /** A `watch` line the helper wrote for an opencode session waiting on a shell permission (helper 2.0.0, opencode 2.3.2). */
    private val line = """{"snapshot":[{"sessionId":"ses_dcc9ffdacffeD12rnoLQQ3SO9j","short":"LQQ3SO9j","backend":"opencode",
        "cwd":"/work/octest","name":"Running echo hi in shell","intent":null,"state":"needs_you","waitingFor":"shell: ls",
        "handoff":false,"pending":{"kind":"permission","toolUseId":"call-10fd","toolName":"Bash","summary":"shell: ls",
        "inputJson":"{\"command\": \"ls\"}"},"process":"live","heldBy":"daemon","startedAt":1796158259803,
        "updatedAt":1796158365810,"lastText":null,"tokens":7269,"model":"opencode/deepseek-v4.1-flash-free",
        "permissionMode":null,"inFlight":{"tasks":0,"queued":0,"kinds":[]},"children":[],"gitBranch":null}]}"""
        .replace("\n", "").replace("\n        ", "")

    @Test
    fun decodesAnOpencodeSession() {
        val msg = SessionProtocol.parseWatchLine(line.lines().joinToString("") { it.trim() }) as app.tether.core.WatchMessage.Snapshot
        val s = msg.sessions.single()
        assertEquals("ses_dcc9ffdacffeD12rnoLQQ3SO9j", s.sessionId)
        assertEquals("LQQ3SO9j", s.short)
        assertTrue(s.isOpencode)
        assertTrue(s.isLive)
        assertFalse(s.heldByTerminal)
        assertEquals(SessionState.NEEDS_YOU, s.state)
        val p = s.pending as SessionPending.Permission
        assertEquals("Bash", p.toolName)
        assertEquals("call-10fd", p.toolUseId)
        assertEquals("Running echo hi in shell", s.title)
    }

    @Test
    fun claudeSessionsHaveNoBackend() {
        val s = SessionProtocol.parseSessionList("""{"sessions":[{"sessionId":"2b068a95-2e83-45c7-b080-2210563c6c61"}]}""").single()
        assertFalse(s.isOpencode)
        assertEquals(null, s.backend)
        assertEquals("Claude Code", Backends.label(s.backend))
        assertEquals("opencode", Backends.label(Backends.OPENCODE))
    }

    @Test
    fun opencodeModelChipsStartWithItsDefault() {
        val models = listOf(ModelOption("opencode/big", "Big", "Default · opencode"), ModelOption("local/glm", "GLM", "local"))
        assertEquals(listOf("default", "opencode/big", "local/glm"), otherModelChoices(Backends.OPENCODE, models, "default").map { it.value })
        assertEquals("other/x", otherModelChoices(Backends.OPENCODE, models, "other/x").last().value)
    }
}
