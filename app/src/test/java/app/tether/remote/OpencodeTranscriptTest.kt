package app.tether.remote

import app.tether.core.ChatItem
import app.tether.core.FollowEvent
import app.tether.core.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The helper's `follow` of an opencode session (recorded from opencode 2.3.2, paths shortened) read by the same
 * reducer as Claude Code transcripts: a shell call allowed, a question answered, a shell call denied.
 */
class OpencodeTranscriptTest {

    private fun follow(): List<FollowEvent> {
        val url = javaClass.classLoader!!.getResource("fixtures/opencode/follow_session.jsonl") ?: error("missing fixture")
        return url.readText().lines().filter { it.isNotBlank() }.mapNotNull { SessionProtocol.parseFollowLine(it) }
    }

    private fun feed(r: TranscriptReducer, events: List<FollowEvent>) {
        for (e in events) if (e is FollowEvent.Line) r.acceptTranscript(e.json)
    }

    @Test
    fun readsLikeAClaudeCodeConversation() {
        val events = follow()
        assertTrue(events.any { it is FollowEvent.CaughtUp })
        val r = TranscriptReducer()
        feed(r, events)
        val state = r.snapshot()
        val users = state.items.filterIsInstance<ChatItem.User>()
        assertEquals("Run the shell command `echo hi` and tell me what it printed.", users.first().text)
        val tools = state.items.filterIsInstance<ChatItem.ToolCall>()
        val shells = tools.filter { it.name == "Bash" }
        assertEquals(3, shells.size)
        assertEquals(ToolStatus.SUCCESS, shells.first().status)
        assertTrue(shells.first().inputJson.contains("echo hi"))
        assertEquals(ToolStatus.DENIED, shells.last().status)
        assertEquals(ToolStatus.SUCCESS, tools.single { it.name == "AskUserQuestion" }.status)
        assertTrue(state.items.filterIsInstance<ChatItem.AssistantText>().any { it.text.contains("blue", ignoreCase = true) })
        assertEquals("Running echo hi in shell", state.title)
    }

    @Test
    fun aResumedFollowAddsNothingTwice() {
        val events = follow()
        val r = TranscriptReducer()
        feed(r, events)
        val once = r.snapshot().items.map { it.key }
        feed(r, events) // a reconnect replays everything
        assertEquals(once, r.snapshot().items.map { it.key })
        assertFalse(once.isEmpty())
    }
}
