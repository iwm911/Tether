package app.tether.ui.machine

import app.tether.core.ClaudeRemote
import app.tether.core.MachineAccounts
import app.tether.ui.home.attempt
import app.tether.ui.home.humanMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where an "Add account" sign-in is. */
sealed interface AccountLogin {
    data object Starting : AccountLogin
    /** Waiting for the code the sign-in page at [url] shows. */
    data class Waiting(val url: String, val submitting: Boolean = false, val error: String? = null) : AccountLogin
    data class Failed(val message: String) : AccountLogin
}

data class AccountsUi(
    val data: MachineAccounts? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** Id of the account being switched to or forgotten. */
    val busy: String? = null,
    val login: AccountLogin? = null,
)

/**
 * The Claude accounts of one machine: list, switch, forget, and add one by signing in from the phone.
 * [say] gets short confirmations and failures for a snackbar.
 */
class AccountsController(
    private val scope: CoroutineScope,
    private val remote: ClaudeRemote,
    private val connectionId: String,
    private val machineName: () -> String,
    private val say: (String) -> Unit,
    /** Called after Claude Code on the machine changed accounts (cached model lists etc. are stale). */
    private val onChanged: () -> Unit = {},
) {
    private val _state = MutableStateFlow(AccountsUi())
    val state: StateFlow<AccountsUi> = _state.asStateFlow()

    fun load(): Job = scope.launch {
        _state.update { it.copy(loading = true) }
        attempt { remote.accounts(connectionId) }
            .onSuccess { a ->
                _state.update { s ->
                    // A sign-in started earlier (another visit, the app restarted) is still waiting: offer to finish it.
                    val login = s.login ?: a.pendingLoginUrl?.let { AccountLogin.Waiting(it) }
                    s.copy(data = a, loading = false, error = null, login = login)
                }
            }
            .onFailure { e ->
                // An older helper without accounts answers "Unknown command": just don't show the feature.
                _state.update { it.copy(loading = false, error = e.humanMessage()) }
            }
    }

    fun switchTo(accountId: String) {
        val s = _state.value
        if (s.busy != null || s.data?.current?.id == accountId) return
        _state.update { it.copy(busy = accountId) }
        scope.launch {
            attempt { remote.useAccount(connectionId, accountId) }
                .onSuccess { a ->
                    _state.update { it.copy(data = a, busy = null, error = null) }
                    onChanged()
                    say("${machineName()} now uses ${a.current?.label ?: "that account"}")
                }
                .onFailure { e ->
                    _state.update { it.copy(busy = null) }
                    say("Couldn't switch accounts — ${e.humanMessage()}")
                    load()
                }
        }
    }

    fun forget(accountId: String) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = accountId) }
        scope.launch {
            attempt { remote.forgetAccount(connectionId, accountId) }
                .onSuccess { a -> _state.update { it.copy(data = a, busy = null) } }
                .onFailure { e ->
                    _state.update { it.copy(busy = null) }
                    say("Couldn't remove the account — ${e.humanMessage()}")
                }
        }
    }

    fun startLogin() {
        if (_state.value.login is AccountLogin.Starting) return
        _state.update { it.copy(login = AccountLogin.Starting) }
        scope.launch {
            attempt { remote.startAccountLogin(connectionId) }
                .onSuccess { url -> _state.update { it.copy(login = AccountLogin.Waiting(url)) } }
                .onFailure { e -> _state.update { it.copy(login = AccountLogin.Failed(e.humanMessage())) } }
        }
    }

    fun submitCode(code: String) {
        val w = _state.value.login as? AccountLogin.Waiting ?: return
        if (w.submitting || code.isBlank()) return
        _state.update { it.copy(login = w.copy(submitting = true, error = null)) }
        scope.launch {
            attempt { remote.finishAccountLogin(connectionId, code) }
                .onSuccess { a ->
                    _state.update { it.copy(data = a, login = null, error = null) }
                    onChanged()
                    say("Added ${a.accounts.firstOrNull { it.id == a.added }?.label ?: a.current?.label ?: "the account"} — ${machineName()} uses it now")
                }
                .onFailure { e ->
                    val code = (e as? app.tether.remote.RemoteException)?.code
                    _state.update {
                        // A wrong code ends Claude Code's sign-in: start over. Anything else may be retried.
                        it.copy(login = if (code == "ELOGIN" || code == "ESTALE") AccountLogin.Failed(e.humanMessage()) else w.copy(submitting = false, error = e.humanMessage()))
                    }
                    load()
                }
        }
    }

    fun cancelLogin() {
        val was = _state.value.login
        _state.update { it.copy(login = null) }
        if (was is AccountLogin.Waiting || was is AccountLogin.Starting) {
            scope.launch { attempt { remote.cancelAccountLogin(connectionId) } }
        }
    }

    /** Closes a failed sign-in's message without touching the machine. */
    fun dismissLogin() = _state.update { it.copy(login = null) }
}
