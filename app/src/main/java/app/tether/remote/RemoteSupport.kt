package app.tether.remote

import app.tether.core.ClaudeAccount
import app.tether.core.MachineAccounts
import app.tether.core.ModelOption
import app.tether.core.SlashCommand
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/** A failure the remote side explained in a human sentence (helper `{"error": …}`, missing python…). */
class RemoteException(
    message: String,
    cause: Throwable? = null,
    /** Helper error code (`ENODAEMON`, `EHELD`… see [app.tether.core.SessionErrorCodes]) when it sent one. */
    val code: String? = null,
) : Exception(message, cause)

internal object RemoteJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    /** Parses one JSONL line into an object, or null for blanks / non-objects / garbage. */
    fun parseObject(line: String): JsonObject? {
        val t = line.trim()
        if (t.isEmpty() || t[0] != '{') return null
        return try {
            json.parseToJsonElement(t) as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    fun parseElement(text: String?): JsonElement? {
        if (text.isNullOrBlank()) return null
        return try {
            json.parseToJsonElement(text)
        } catch (_: Exception) {
            null
        }
    }
}

// ───────────────────────────── JsonObject accessors (null-safe, type-tolerant) ─────────────────────────────

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.str(key: String): String? {
    val p = this[key] as? JsonPrimitive ?: return null
    return if (p.isString) p.content else null
}

internal fun JsonObject.long(key: String): Long? {
    val p = this[key] as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.longOrNull ?: p.doubleOrNull?.toLong()
}

internal fun JsonObject.int(key: String): Int? = long(key)?.toInt()

internal fun JsonObject.double(key: String): Double? {
    val p = this[key] as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.doubleOrNull
}

internal fun JsonObject.bool(key: String): Boolean? {
    val p = this[key] as? JsonPrimitive ?: return null
    if (p.isString) return null
    return p.booleanOrNull
}

internal fun isoToEpochMs(s: String?): Long? {
    if (s.isNullOrBlank()) return null
    return try {
        Instant.parse(s).toEpochMilli()
    } catch (_: Exception) {
        null
    }
}

/** POSIX single-quote shell quoting — safe for any byte sequence except NUL. */
internal fun shellQuote(s: String): String {
    if (s.isEmpty()) return "''"
    if (s.all { it.isLetterOrDigit() || it in "@%+=:,./_-" }) return s
    return "'" + s.replace("'", "'\"'\"'") + "'"
}

/** UTF-8 encoded length of [s] without allocating (surrogate pairs = 4 bytes). */
internal fun utf8Length(s: String): Int {
    var n = 0
    var i = 0
    val len = s.length
    while (i < len) {
        val c = s[i]
        when {
            c.code < 0x80 -> n += 1
            c.code < 0x800 -> n += 2
            Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s[i + 1]) -> {
                n += 4
                i++
            }
            else -> n += 3
        }
        i++
    }
    return n
}

/** The `commands` array of Claude Code's initialize reply (also what the helper's `commands` returns). */
internal fun parseSlashCommands(arr: JsonArray?): List<SlashCommand> = arr?.mapNotNull { c ->
    val co = c as? JsonObject ?: return@mapNotNull null
    val name = co.str("name") ?: return@mapNotNull null
    SlashCommand(name = name, description = co.str("description").orEmpty(), argumentHint = co.str("argumentHint").orEmpty())
}.orEmpty()

/** The `models` array of Claude Code's initialize reply (also what the helper's `models` returns). */
internal fun parseModelOptions(arr: JsonArray?): List<ModelOption> = arr?.mapNotNull { m ->
    val mo = m as? JsonObject ?: return@mapNotNull null
    val value = mo.str("value")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    ModelOption(
        value = value,
        displayName = mo.str("displayName")?.takeIf { it.isNotBlank() } ?: value,
        description = mo.str("description").orEmpty(),
        resolvedModel = mo.str("resolvedModel")?.takeIf { it.isNotBlank() },
    )
}.orEmpty().distinctBy { it.value }

/** The helper's accounts reply (`accounts`, `account-use`, `account-forget`, `account-login-code`). */
internal fun parseMachineAccounts(o: JsonObject): MachineAccounts {
    val list = o.arr("accounts") ?: throw java.io.IOException("no accounts")
    return MachineAccounts(
        accounts = list.mapNotNull { a ->
            val ao = a as? JsonObject ?: return@mapNotNull null
            val id = ao.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ClaudeAccount(
                id = id,
                email = ao.str("email")?.takeIf { it.isNotBlank() },
                name = ao.str("name")?.takeIf { it.isNotBlank() },
                org = ao.str("org")?.takeIf { it.isNotBlank() },
                plan = ao.str("plan")?.takeIf { it.isNotBlank() },
                current = ao.bool("current") == true,
                lastUsedAt = ao.long("lastUsedAt"),
                signInExpiresAt = ao.long("signInExpiresAt"),
                expired = ao.bool("expired") == true,
            )
        },
        supported = o.bool("supported") != false,
        reason = o.str("reason"),
        pendingLoginUrl = o.obj("login")?.str("url"),
        added = o.str("added"),
    )
}

internal fun projectNameOf(path: String): String = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }

internal fun friendlyMessage(e: Throwable): String {
    val m = e.message?.trim()
    if (!m.isNullOrEmpty()) return m
    return when (e) {
        is java.net.UnknownHostException -> "Host not found."
        is java.net.SocketTimeoutException -> "The machine did not answer in time."
        is java.net.ConnectException -> "Could not connect to the machine."
        is java.io.IOException -> "The connection to the machine was lost."
        else -> e.javaClass.simpleName
    }
}
