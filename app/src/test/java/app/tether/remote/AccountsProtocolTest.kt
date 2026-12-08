package app.tether.remote

import app.tether.core.ClaudeAccount
import app.tether.ui.machine.accountDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountsProtocolTest {
    private val day = 86_400_000L

    @Test
    fun parsesTheHelpersAccountsReply() {
        val o = RemoteJson.parseObject(
            """{"accounts":[{"id":"aaaaaaaaaaaaaaaa","email":"a@example.com","name":"A","org":"A org","plan":"Claude Max",
               "current":true,"lastUsedAt":5,"signInExpiresAt":99},
               {"id":"bbbbbbbbbbbbbbbb","email":"b@example.com","current":false,"expired":true},
               {"email":"no id: dropped"}],
               "current":"aaaaaaaaaaaaaaaa","supported":true,"login":{"url":"https://claude.ai/oauth/authorize?z"},"added":"bbbbbbbbbbbbbbbb"}""",
        )!!
        val a = parseMachineAccounts(o)
        assertEquals(listOf("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb"), a.accounts.map { it.id })
        assertEquals("a@example.com", a.current?.email)
        assertEquals("Claude Max", a.current?.plan)
        assertEquals(99L, a.current?.signInExpiresAt)
        assertTrue(a.accounts[1].expired)
        assertTrue(a.supported)
        assertEquals("https://claude.ai/oauth/authorize?z", a.pendingLoginUrl)
        assertEquals("bbbbbbbbbbbbbbbb", a.added)
    }

    @Test
    fun unsupportedMachineCarriesItsReason() {
        val a = parseMachineAccounts(RemoteJson.parseObject("""{"accounts":[],"current":null,"supported":false,"reason":"env"}""")!!)
        assertFalse(a.supported)
        assertEquals("env", a.reason)
        assertNull(a.current)
    }

    @Test
    fun detailLine() {
        val now = 1_000 * day
        val base = ClaudeAccount(id = "x", email = "a@example.com", plan = "Claude Max", org = "a@example.com's Organization")
        assertEquals("Claude Max" to false, accountDetail(base, now))
        assertEquals("Claude Max · In use" to false, accountDetail(base.copy(current = true), now))
        assertEquals("Claude Max · Sign-in runs out in 2 days" to true, accountDetail(base.copy(signInExpiresAt = now + 2 * day + 5), now))
        assertTrue(accountDetail(base.copy(expired = true), now)!!.second)
        assertEquals("Claude Pro · Acme" to false, accountDetail(ClaudeAccount(id = "y", email = "b@x.io", plan = "Claude Pro", org = "Acme"), now))
        assertNull(accountDetail(ClaudeAccount(id = "z", email = "c@x.io"), now))
    }
}
