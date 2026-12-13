package app.tether.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tether.core.ModelOption
import app.tether.core.ASK_USER_QUESTION
import app.tether.core.Backends
import app.tether.core.AppSettings
import app.tether.core.ChatItem
import app.tether.core.Connection
import app.tether.core.ConversationState
import app.tether.core.PermissionDecision
import app.tether.core.PermissionMode
import app.tether.core.RunStatus
import app.tether.core.Session
import app.tether.core.SessionErrorCodes
import app.tether.core.SessionDecision
import app.tether.core.SessionHub
import app.tether.core.SessionKey
import app.tether.core.SessionLive
import app.tether.core.SessionPending
import app.tether.core.SessionProcess
import app.tether.core.SessionRef
import app.tether.core.SlashCommand
import app.tether.remote.RemoteException
import app.tether.ui.components.projectName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Everything the session screen draws. */
data class SessionChatUiState(
    val ref: SessionRef,
    /** A subagent's transcript, read-only; null for the session itself. */
    val agentId: String?,
    val conversation: ConversationState,
    /** Rows to render: transcript + draft, filtered, with peer rows. */
    val items: List<ChatItem>,
    val machineName: String?,
    val machineAccent: Int,
    val showThinking: Boolean,
    val compactTools: Boolean,
    /** A message is on its way (upload + send). */
    val sending: Boolean = false,
    /** The message being sent had to wake a retired session first. */
    val waking: Boolean = false,
    val respondingIds: Set<String> = emptySet(),
    /** Why the last answer to a question didn't go through, by request id (shown in the question panel). */
    val respondErrors: Map<String, String> = emptyMap(),
    /** Keys for a dialog are on their way. */
    val pressing: Boolean = false,
    val stopping: Boolean = false,
    val removing: Boolean = false,
    /** Effective mode / model, including an optimistic value right after a chip tap. */
    val permissionMode: String?,
    val model: String?,
) {
    val live: SessionLive? get() = conversation.live
    val session: Session? get() = live?.session
    val readOnly: Boolean get() = agentId != null
    val heldByTerminal: Boolean get() = live?.heldByTerminal == true
    /** Another agent's session: no Shift+Tab, /btw or message editing (those drive Claude Code's terminal). */
    val otherAgent: Boolean get() = session?.backend in Backends.others
    val agentName: String get() = Backends.agentName(session?.backend)
    /** opencode has no way to stop a session (Esc is all there is) or to switch its model. */
    val opencode: Boolean get() = session?.isOpencode == true
    /** No worker runs: the next message wakes it (same id). Unknown sessions count as retired. */
    val retired: Boolean get() = session?.process != SessionProcess.LIVE
    val working: Boolean get() = conversation.status == RunStatus.WORKING
    /**
     * The dialog panel: the one the helper cut from the screen, or — when the session needs you and nothing
     * could be read (screen fetch failed, not registered yet, an unknown wait) — an empty one, so the key pad
     * is always there to answer it (decision 5).
     */
    val dialog: SessionPending.Dialog?
        get() {
            (live?.pending as? SessionPending.Dialog)?.let { return it }
            val s = session ?: return null
            // A hand-off has nothing on screen to answer: the composer is the answer, no empty key pad.
            return if (!readOnly && !otherAgent && s.needsYou && !s.handoff && !s.heldByTerminal && live?.pending == null) {
                SessionPending.Dialog(title = waitTitle(s.waitingFor))
            } else null
        }
    val title: String
        get() = session?.title?.takeIf { it.isNotBlank() }
            ?: conversation.title?.takeIf { it.isNotBlank() }
            ?: conversation.cwd?.let(::projectName)
            ?: ref.short
    /** The project folder's name, for the header; null when unknown or already the title. */
    val project: String?
        get() = (session?.cwd?.takeIf { it.isNotBlank() } ?: conversation.cwd?.takeIf { it.isNotBlank() })
            ?.let(::projectName)?.takeIf { it != title }
}

/**
 * A sent message being edited in the composer: sending rewinds the session to before it (Claude Code's
 * /rewind) and sends the composer's text in its place. [draft] is what the composer held before, put back
 * on cancel.
 */
data class EditingMessage(
    val uuid: String,
    val original: String,
    val draft: String = "",
    /** Also put the files back the way they were before that message (Claude Code's "Restore code"). */
    val restoreCode: Boolean = false,
)

/** A title for an unread wait from Claude Code's own name for it ("goal proposal", "sandbox request"…), or "". */
internal fun waitTitle(waitingFor: String?): String = when (val w = waitingFor?.trim().orEmpty()) {
    "", "dialog open", "input needed" -> ""
    "permission prompt" -> "Claude Code needs your permission"
    "goal proposal" -> "Claude proposed a session goal"
    "sandbox request" -> "A sandboxed command needs network access"
    else -> "Waiting for $w"
}

private data class LocalSessionState(
    val sending: Boolean = false,
    val waking: Boolean = false,
    val respondingIds: Set<String> = emptySet(),
    val respondErrors: Map<String, String> = emptyMap(),
    val pressing: Boolean = false,
    val stopping: Boolean = false,
    val removing: Boolean = false,
    val pendingMode: String? = null,
    val pendingModeBase: String? = null,
    val pendingModel: String? = null,
    val pendingModelBase: String? = null,
    /** A model change is on its way (it may be waking the session): its label holds until the send returns. */
    val modelSending: Boolean = false,
)

/**
 * One Claude Code session (or one of its subagents, read-only) on [SessionHub]: history then live
 * events, and everything an attached terminal could type — messages, slash commands, Shift+Tab,
 * Esc, prompt answers, dialog keys.
 */
@OptIn(FlowPreview::class)
class SessionChatViewModel(
    private val hub: SessionHub,
    val ref: SessionRef,
    val agentId: String? = null,
    settings: StateFlow<AppSettings>,
    machine: Flow<Connection?> = flowOf(null),
    private val loadCommands: suspend (connectionId: String, cwd: String) -> List<SlashCommand> = { _, _ -> emptyList() },
    /** How long an optimistic mode / model label waits for the session to confirm it. */
    private val optimisticTimeoutMs: Long = 8_000,
    /** Where the item list is computed (off the main thread). */
    compute: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
    bindDraft: (ComposerState, kotlinx.coroutines.CoroutineScope) -> Unit = { _, _ -> },
) : ViewModel() {

    private val local = MutableStateFlow(LocalSessionState())
    private val conv: StateFlow<ConversationState> = hub.open(ref, agentId)

    /** The composer draft lives here so it survives rotation and a failed send can be restored. */
    val composer = ComposerState()

    private val _messages = Channel<String>(Channel.BUFFERED)
    /** One-shot human messages for the snackbar. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    private val _closed = Channel<Unit>(Channel.BUFFERED)
    /** Emits once the session was removed: the screen goes back. */
    val closed: Flow<Unit> = _closed.receiveAsFlow()

    private val machineFlow = machine.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val state: StateFlow<SessionChatUiState> = combine(conv, settings, local, machineFlow) { c, s, l, m ->
        SessionChatUiState(
            ref = ref,
            agentId = agentId,
            conversation = c.copy(pendingPermissions = withSessionSuggestions(c.pendingPermissions, c.live?.session?.backend)),
            items = sessionChatItems(c, s.showThinking),
            machineName = m?.name,
            machineAccent = m?.accent ?: 0,
            showThinking = s.showThinking,
            compactTools = s.compactTools,
            sending = l.sending,
            waking = l.waking,
            respondingIds = l.respondingIds,
            respondErrors = l.respondErrors,
            pressing = l.pressing,
            stopping = l.stopping,
            removing = l.removing,
            permissionMode = l.pendingMode ?: c.permissionMode,
            model = l.pendingModel ?: c.model,
        )
    }
        .flowOn(compute)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            SessionChatUiState(
                ref = ref,
                agentId = agentId,
                conversation = conv.value,
                items = emptyList(),
                machineName = null,
                machineAccent = 0,
                showThinking = settings.value.showThinking,
                compactTools = settings.value.compactTools,
                permissionMode = conv.value.permissionMode,
                model = conv.value.model,
            ),
        )

    /** Slash commands of the session's folder, for the `/` popup (sent as text like a terminal would). */
    val commands: StateFlow<List<SlashCommand>> = run {
        val out = MutableStateFlow<List<SlashCommand>>(emptyList())
        viewModelScope.launch {
            conv.map { it.cwd?.takeIf { c -> c.isNotBlank() } }.distinctUntilChanged().debounce(300).collectLatest { cwd ->
                if (cwd == null || agentId != null) return@collectLatest
                out.value = try {
                    loadCommands(ref.connectionId, cwd)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }
        out.asStateFlow()
    }

    /** The /model choices of the session's agent on its machine, for the model sheet (empty until known). */
    val models: StateFlow<List<ModelOption>> =
        if (agentId != null) MutableStateFlow(emptyList<ModelOption>()).asStateFlow()
        else viewModelScope.modelsFor(hub, flowOf(ref.connectionId), state.map { it.session?.backend }.distinctUntilChanged())

    init {
        bindDraft(composer, viewModelScope)
        viewModelScope.launch { conv.collect(::reconcileOptimistic) }
    }

    private fun reconcileOptimistic(next: ConversationState) {
        val l = local.value
        var changed = l
        if (l.pendingMode != null && (next.permissionMode == l.pendingMode || next.permissionMode != l.pendingModeBase)) {
            changed = changed.copy(pendingMode = null, pendingModeBase = null)
        }
        if (l.pendingModel != null && (next.model == l.pendingModel || (!l.modelSending && next.model != l.pendingModelBase))) {
            changed = changed.copy(pendingModel = null, pendingModelBase = null)
        }
        if (changed !== l) local.value = changed
    }

    private fun say(text: String) { _messages.trySend(text) }

    private fun describe(t: Throwable): String = when ((t as? RemoteException)?.code) {
        SessionErrorCodes.EHELD -> if (state.value.session?.isGrok == true) heldByTerminalText(state.value.machineName, grok = true) else "A terminal on ${state.value.machineName ?: "the machine"} has this session open — type /bg there to continue here"
        SessionErrorCodes.ENODAEMON -> t.message?.trim()?.takeIf { it.isNotEmpty() && state.value.otherAgent }
            ?: "Claude Code's background service isn't running on ${state.value.machineName ?: "the machine"}"
        // The helper says which: no such session, or a stopped one that needs a message to wake it.
        SessionErrorCodes.ENOSESSION -> t.message?.trim()?.takeIf { it.isNotEmpty() } ?: "This session no longer exists on the machine"
        // The helper says why: another prompt took its place, or the prompt isn't on the machine's screen.
        SessionErrorCodes.ESTALE -> t.message?.trim()?.takeIf { it.isNotEmpty() } ?: "${state.value.agentName} moved on — that prompt isn't open any more"
        else -> t.message?.trim()?.takeIf { it.isNotEmpty() } ?: t::class.simpleName?.let { "Something went wrong ($it)" } ?: "Something went wrong"
    }

    private fun launchAction(failure: String, block: suspend () -> Unit): Job = viewModelScope.launch {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            say("$failure — ${describe(t)}")
        }
    }

    // ── messages ──

    // ── editing a sent message ──

    private val _editing = MutableStateFlow<EditingMessage?>(null)
    /** The sent message the composer is editing, if any. */
    val editing: StateFlow<EditingMessage?> = _editing.asStateFlow()

    /** Puts a sent message in the composer to edit; the next send replaces it (and everything after it). */
    fun startEdit(item: ChatItem.User) {
        val uuid = item.uuid ?: return
        if (agentId != null || item.command || state.value.heldByTerminal || state.value.otherAgent) return
        val draft = _editing.value?.draft ?: composer.value.text
        _editing.value = EditingMessage(uuid = uuid, original = item.text, draft = draft)
        composer.value = TextFieldValue(item.text, TextRange(item.text.length))
    }

    fun setRestoreCode(on: Boolean) {
        _editing.update { it?.copy(restoreCode = on) }
    }

    /** Stops editing and puts back what the composer held before. */
    fun cancelEdit() {
        val e = _editing.value ?: return
        _editing.value = null
        composer.value = TextFieldValue(e.draft, TextRange(e.draft.length))
    }

    private fun sendEdit(e: EditingMessage) {
        val (text, attachments) = composer.take() ?: return
        _editing.value = null
        local.update { it.copy(sending = true, waking = state.value.retired) }
        viewModelScope.launch {
            try {
                val restored = hub.rewind(ref, e.uuid, text, attachments.map { it.image }, e.restoreCode)
                if (e.restoreCode && !restored) say("That message changed no files — only the conversation went back")
                if (e.draft.isNotBlank() && composer.isEmpty) composer.value = TextFieldValue(e.draft, TextRange(e.draft.length))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                composer.restore(text, attachments)
                if ((t as? RemoteException)?.code == SessionErrorCodes.EREWOUND) {
                    // The conversation went back already: what's left is an ordinary send.
                    say("Went back to before that message, but your new text didn't go in — ${describe(t)}. Send it again.")
                } else {
                    if (_editing.value == null) _editing.value = e
                    say("Couldn't edit the message — ${describe(t)}")
                }
            } finally {
                local.update { it.copy(sending = false, waking = false) }
            }
        }
    }

    /** Sends the composer's draft (text, slash command or images). A retired session wakes first. */
    fun send() {
        if (agentId != null || local.value.sending) return
        _editing.value?.let { sendEdit(it); return }
        if (askAside()) return
        val (text, attachments) = composer.take() ?: return
        val wake = state.value.retired
        local.update { it.copy(sending = true, waking = wake) }
        viewModelScope.launch {
            try {
                hub.send(ref, text, attachments.map { it.image })
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                composer.restore(text, attachments)
                say("Couldn't send — ${describe(t)}")
            } finally {
                local.update { it.copy(sending = false, waking = false) }
            }
        }
    }

    // ── /btw ──

    private val _btw = MutableStateFlow<BtwState?>(null)
    /** The open /btw side question, if any. */
    val btw: StateFlow<BtwState?> = _btw.asStateFlow()
    private var btwJob: Job? = null

    /**
     * A `/btw …` draft is a side question: answered in a sheet, never added to the conversation. Staged
     * images stay in the composer (side questions are text only). False when the draft isn't one.
     */
    private fun askAside(): Boolean {
        val question = btwQuestion(composer.value.text) ?: return false
        if (state.value.otherAgent) {
            say("/btw is a Claude Code command — ${state.value.agentName} sessions don't have it")
            return true
        }
        if (question.isEmpty()) {
            say("Type a question after /btw")
            return true
        }
        composer.value = TextFieldValue("")
        btwJob?.cancel()
        _btw.value = BtwState(question)
        btwJob = viewModelScope.launch {
            val next = try {
                BtwState(question, answer = hub.btw(ref, question).ifBlank { "(No answer)" })
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                BtwState(question, error = describe(t))
            }
            _btw.update { if (it?.question == question) next else it }
        }
        return true
    }

    /** Closes the sheet. A question still being answered is dropped (the machine puts its panel away). */
    fun dismissBtw() {
        btwJob?.cancel()
        btwJob = null
        _btw.value = null
    }

    // ── keys ──

    /** Presses keys in the session's terminal (dialogs, the key pad). */
    fun pressKeys(keys: List<SessionKey>) {
        if (keys.isEmpty() || agentId != null) return
        local.update { it.copy(pressing = true) }
        viewModelScope.launch {
            try {
                hub.key(ref, keys)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                say("Couldn't press that — ${describe(t)}")
            } finally {
                local.update { it.copy(pressing = false) }
            }
        }
    }

    /** The stop button: Esc, like in the terminal. The session stays. */
    fun interrupt() = launchAction("Couldn't interrupt") { hub.interrupt(ref) }

    /** Shift+Tab needs a running session: a stopped one changes mode after a message wakes it. */
    val modeChangeable: Boolean get() = agentId == null && !state.value.retired && !state.value.heldByTerminal && !state.value.otherAgent

    /**
     * The mode chip: one Shift+Tab. Returns the mode it should land on (for the chip's toast); the helper
     * reports where it really landed (auto mode is skipped on models that don't offer it).
     */
    fun cycleMode(): PermissionMode? {
        if (!modeChangeable) {
            if (state.value.retired) say("Send a message to wake this session, then change its mode")
            return null
        }
        val next = nextMode(state.value.permissionMode)
        moveMode(next, cycleOnce = true)
        return next
    }

    /** The mode sheet: Shift+Tab until the session shows [mode] (the helper reads the footer after each press). */
    fun setMode(mode: PermissionMode) {
        if (!modeChangeable) {
            if (state.value.retired) say("Send a message to wake this session, then change its mode")
            return
        }
        val presses = modeKeyPresses(state.value.permissionMode, mode)
        if (presses == null) {
            say("${mode.label} mode can only be chosen when the session starts")
            return
        }
        if (presses == 0) return
        moveMode(mode, cycleOnce = false)
    }

    private fun moveMode(target: PermissionMode, cycleOnce: Boolean) {
        if (agentId != null) return
        val base = conv.value.permissionMode
        local.update { it.copy(pendingMode = target.cli, pendingModeBase = base) }
        viewModelScope.launch {
            try {
                val landed = hub.setMode(ref, if (cycleOnce) null else target.cli)
                if (landed != null && landed != target.cli) {
                    // The cycle skipped the predicted mode (e.g. auto mode on a model without it): show the real one.
                    local.update { it.copy(pendingMode = landed, pendingModeBase = base) }
                }
                val shown = landed ?: target.cli
                expireOptimistic { it.pendingMode == shown }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                local.update { it.copy(pendingMode = null, pendingModeBase = null) }
                say("Couldn't switch to ${target.label} — ${describe(t)}")
            }
        }
    }

    /** The model chip: types `/model <x>` into the session. */
    fun setModel(model: String) {
        if (agentId != null) return
        val base = conv.value.model
        if (model == (local.value.pendingModel ?: base)) return
        // `/model X` is a message: a stopped session wakes for it (that can take a while), shown like a send.
        val wake = state.value.retired
        local.update { it.copy(pendingModel = model, pendingModelBase = base, modelSending = true, waking = it.waking || wake) }
        viewModelScope.launch {
            try {
                hub.send(ref, modelCommand(model))
                local.update { it.copy(modelSending = false, waking = if (wake) false else it.waking) }
                expireOptimistic { it.pendingModel == model }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                local.update { it.copy(pendingModel = null, pendingModelBase = null, modelSending = false, waking = if (wake) false else it.waking) }
                say("Couldn't change model — ${describe(t)}")
            }
        }
    }

    /** An optimistic label the session never confirmed falls back to what it reports. */
    private suspend fun expireOptimistic(stillPending: (LocalSessionState) -> Boolean) {
        delay(optimisticTimeoutMs)
        local.update { l ->
            if (!stillPending(l)) l
            else l.copy(pendingMode = null, pendingModeBase = null, pendingModel = null, pendingModelBase = null)
        }
    }

    // ── prompts ──

    /** Answers the permission / question panel. [requestId] is the tool_use id of the prompt. */
    fun respond(requestId: String, decision: PermissionDecision) {
        if (requestId in local.value.respondingIds || agentId != null) return
        val toolName = conv.value.pendingPermissions.firstOrNull { it.requestId == requestId }?.toolName.orEmpty()
        local.update { it.copy(respondingIds = it.respondingIds + requestId, respondErrors = it.respondErrors - requestId) }
        viewModelScope.launch {
            try {
                when (val r = sessionReplyFor(toolName, decision)) {
                    is SessionReply.Answer -> hub.answer(ref, r.decision, r.message, toolUseId = requestId.ifBlank { null })
                    is SessionReply.Ask -> hub.ask(ref, r.answers, toolUseId = requestId.ifBlank { null })
                    // No terminal to press Esc in: a question that is denied is skipped.
                    SessionReply.Dismiss -> if (state.value.session?.isGrok == true) hub.answer(ref, SessionDecision.DENY, null, toolUseId = requestId)
                    else hub.key(ref, listOf(SessionKey.Esc))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // A question shows its error in its own panel, next to the Submit that failed: a snackbar hides behind it.
                if (toolName == ASK_USER_QUESTION) local.update { it.copy(respondErrors = it.respondErrors + (requestId to describe(t))) }
                else say("Couldn't answer ${state.value.agentName} — ${describe(t)}")
            } finally {
                local.update { it.copy(respondingIds = it.respondingIds - requestId) }
            }
        }
    }

    // ── lifecycle ──

    /** Retires the worker; the next message wakes it with the same id and history. */
    fun stop() {
        if (local.value.stopping) return
        local.update { it.copy(stopping = true) }
        viewModelScope.launch {
            try {
                hub.stop(ref)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                say("Couldn't stop the session — ${describe(t)}")
            } finally {
                local.update { it.copy(stopping = false) }
            }
        }
    }

    /** Kills and deletes the session's job (the transcript stays on the machine), then closes. */
    fun remove() {
        if (local.value.removing) return
        local.update { it.copy(removing = true) }
        viewModelScope.launch {
            try {
                hub.remove(ref)
                _closed.send(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                say("Couldn't remove — ${describe(t)}")
            } finally {
                local.update { it.copy(removing = false) }
            }
        }
    }

    /** Nudges the hub to re-read this machine (the follow stream reconnects on its own). */
    fun retry() {
        viewModelScope.launch { runCatching { hub.refresh(ref.connectionId) } }
    }
}
