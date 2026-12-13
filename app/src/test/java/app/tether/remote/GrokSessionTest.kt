package app.tether.remote

import app.tether.core.Backends
import app.tether.core.ChatItem
import app.tether.core.FollowEvent
import app.tether.core.SessionPending
import app.tether.core.SessionState
import app.tether.core.ToolStatus
import app.tether.core.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Grok sessions as the helper sends them (`backend: "grok"`), recorded from Grok 1.0.112 with paths shortened. */
class GrokSessionTest {

    private val line = """{"snapshot":[{"sessionId":"01a26e73-e121-71b0-89dd-8eab82b02621","short":"01a26e73","backend":"grok",""" +
        """"cwd":"/work/gk","name":"Say hi","intent":null,"state":"needs_you","waitingFor":"echo hi","handoff":false,""" +
        """"pending":{"kind":"permission","toolUseId":"call-1","toolName":"Bash","summary":"echo hi","inputJson":"{}",""" +
        """"alwaysLabel":"Always allow bash commands"},"process":"live","heldBy":"daemon","startedAt":1,""" +
        """"updatedAt":2,"tokens":null,"model":"grok-4.7","permissionMode":"default"}]}"""

    @Test
    fun decodesAGrokSession() {
        val s = (SessionProtocol.parseWatchLine(line) as WatchMessage.Snapshot).sessions.single()
        assertTrue(s.isGrok)
        assertFalse(s.isOpencode)
        assertEquals(SessionState.NEEDS_YOU, s.state)
        assertEquals("Grok", s.agentName)
        assertEquals("Always allow bash commands", (s.pending as SessionPending.Permission).alwaysLabel)
        assertEquals(listOf("Claude", "opencode", "Grok"), listOf(null, Backends.OPENCODE, Backends.GROK).map(Backends::agentName))
    }

    @Test
    fun readsLikeAClaudeCodeConversation() {
        val url = javaClass.classLoader!!.getResource("fixtures/grok/follow_session.jsonl") ?: error("missing fixture")
        val events = url.readText().lines().filter { it.isNotBlank() }.mapNotNull { SessionProtocol.parseFollowLine(it) }
        val r = TranscriptReducer()
        repeat(2) { // a reconnect replays everything: nothing shows twice
            for (e in events) if (e is FollowEvent.Line) r.acceptTranscript(e.json)
        }
        val state = r.snapshot()
        assertEquals("Blocked curl-to-file writes and shell checks", state.title)
        assertTrue(state.items.filterIsInstance<ChatItem.User>().any { it.text == "Say only QUEUEDOK" })
        val shells = state.items.filterIsInstance<ChatItem.ToolCall>()
        assertEquals(listOf(ToolStatus.DENIED, ToolStatus.ERROR, ToolStatus.SUCCESS), shells.map { it.status })
        assertTrue(shells.all { it.name == "Bash" })
        assertEquals(1, state.items.filterIsInstance<ChatItem.AssistantText>().count { it.text == "QUEUEDOK" })
        assertEquals("grok-4.7", state.model)
    }

    @Test
    fun onlyRewrittenCommandsAreSentWithoutABubble() {
        assertTrue(GrokRewrittenCommand.matches("/model grok-4.6"))
        assertTrue(GrokRewrittenCommand.matches("/yolo"))
        assertFalse(GrokRewrittenCommand.matches("/yolo, let's go"))
        assertFalse(GrokRewrittenCommand.matches("/model grok 4.6"))
        assertFalse(GrokRewrittenCommand.matches("/model"))
    }
}
