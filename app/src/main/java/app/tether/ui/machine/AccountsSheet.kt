package app.tether.ui.machine

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Login
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tether.core.ClaudeAccount
import app.tether.ui.components.PrimaryButton
import app.tether.ui.components.SecondaryButton
import app.tether.ui.components.TetherTextField
import app.tether.ui.components.rememberHaptics
import app.tether.ui.theme.Space
import app.tether.ui.theme.TetherTheme

private const val DAY_MS = 86_400_000L

/** The header card's account line: who Claude Code on this machine is signed in as; tap to switch. */
@Composable
internal fun AccountLine(ui: AccountsUi, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val data = ui.data ?: return
    val current = data.current
    val others = data.accounts.size - (if (current != null) 1 else 0)
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(TetherTheme.colors.subtleFill)
            .clickable(enabled = data.supported, onClick = onClick)
            .padding(horizontal = Space.md, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.AccountCircle, null, tint = TetherTheme.colors.clay, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("Claude account", style = MaterialTheme.typography.labelMedium, color = TetherTheme.colors.faint)
            Text(
                current?.label ?: if (data.supported) "Not signed in" else "Set by the machine",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (data.supported) {
            Text(
                if (others > 0) "Switch" else "Add",
                style = MaterialTheme.typography.labelLarge,
                color = TetherTheme.colors.clay,
            )
            Icon(Icons.Rounded.ChevronRight, null, tint = TetherTheme.colors.clay, modifier = Modifier.size(18.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountsSheet(
    ui: AccountsUi,
    machineName: String,
    controller: AccountsController,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val haptics = rememberHaptics()
    val data = ui.data
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(bottom = Space.xl),
        ) {
            Column(Modifier.padding(horizontal = Space.gutter)) {
                Text("Claude accounts", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(Space.xs))
                Text(
                    "Saved on $machineName. Switch any time without signing in again; Claude Code on $machineName uses the account you pick.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(Space.md))
            when {
                data == null -> Text(
                    ui.error ?: "Loading…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ui.error != null) TetherTheme.colors.danger else TetherTheme.colors.faint,
                    modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.md),
                )
                !data.supported -> Text(
                    data.reason ?: "Claude Code's account on this machine can't be switched from Tether.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.md),
                )
                else -> {
                    data.accounts.forEach { a ->
                        AccountRow(
                            account = a,
                            busy = ui.busy == a.id,
                            enabled = ui.busy == null && ui.login == null,
                            onSelect = { haptics.tick(); controller.switchTo(a.id) },
                            onForget = { haptics.tick(); controller.forget(a.id) },
                        )
                    }
                    if (data.accounts.isEmpty()) {
                        Text(
                            "Claude Code isn't signed in on $machineName yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TetherTheme.colors.faint,
                            modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.sm),
                        )
                    }
                    Spacer(Modifier.height(Space.md))
                    Box(Modifier.padding(horizontal = Space.gutter)) {
                        when (val login = ui.login) {
                            null -> SecondaryButton(
                                "Add account",
                                onClick = { controller.startLogin() },
                                icon = Icons.Rounded.Add,
                                contentColor = TetherTheme.colors.clay,
                                enabled = ui.busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AccountLogin.Starting -> LoginBox {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = TetherTheme.colors.clay)
                                    Spacer(Modifier.width(Space.md))
                                    Text("Starting sign-in on $machineName…", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            is AccountLogin.Waiting -> LoginCodeStep(login, controller)
                            is AccountLogin.Failed -> LoginBox {
                                Text(login.message, style = MaterialTheme.typography.bodyMedium, color = TetherTheme.colors.danger)
                                Spacer(Modifier.height(Space.sm))
                                Row {
                                    TextButton(onClick = { controller.dismissLogin() }) { Text("Close") }
                                    TextButton(onClick = { controller.startLogin() }) { Text("Try again", color = TetherTheme.colors.clay) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginBox(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(TetherTheme.colors.subtleFill)
            .padding(Space.lg),
    ) { content() }
}

@Composable
private fun LoginCodeStep(login: AccountLogin.Waiting, controller: AccountsController) {
    var code by rememberSaveable(login.url) { mutableStateOf("") }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val openPage = {
        val uri = Uri.parse(login.url)
        val host = uri.host.orEmpty()
        val anthropic = uri.scheme == "https" && (host == "claude.ai" || host.endsWith(".claude.ai") || host == "claude.com" ||
            host.endsWith(".claude.com") || host.endsWith(".anthropic.com"))
        if (anthropic) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
            }
        } else {
            uriHandler.openUri(login.url) // shows the address first
        }
    }
    LoginBox {
        Text("Add an account", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(Space.xs))
        Text(
            "1. Open the sign-in page and sign in with the account to add.\n2. Copy the code the page shows and paste it here.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(Space.md))
        SecondaryButton(
            "Open sign-in page",
            onClick = openPage,
            icon = Icons.AutoMirrored.Rounded.OpenInNew,
            contentColor = TetherTheme.colors.clay,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.md))
        TetherTextField(
            value = code,
            onValueChange = { code = it.trim() },
            label = "Code",
            placeholder = "Paste the code",
            mono = true,
            isError = login.error != null,
            supporting = login.error,
        )
        Spacer(Modifier.height(Space.md))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { controller.cancelLogin() }, enabled = !login.submitting) { Text("Cancel") }
            Spacer(Modifier.weight(1f))
            PrimaryButton(
                "Sign in",
                onClick = { controller.submitCode(code) },
                enabled = code.isNotBlank(),
                loading = login.submitting,
                icon = Icons.Rounded.Login,
            )
        }
    }
}

@Composable
private fun AccountRow(
    account: ClaudeAccount,
    busy: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onForget: () -> Unit,
) {
    val colors = TetherTheme.colors
    val selected = account.current
    val bg by animateColorAsState(if (selected) colors.clay.copy(alpha = 0.09f) else Color.Transparent, label = "acctbg")
    val ring = if (selected) colors.clay else colors.faint.copy(alpha = 0.6f)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.md, vertical = 2.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .selectable(selected = selected, enabled = enabled && !selected && !account.expired, role = Role.RadioButton, onClick = onSelect)
            .padding(start = Space.md, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.clay)
            } else {
                Box(Modifier.size(22.dp).border(2.dp, ring, CircleShape), contentAlignment = Alignment.Center) {
                    if (selected) Box(Modifier.size(10.dp).background(colors.clay, CircleShape))
                }
            }
        }
        Spacer(Modifier.width(Space.lg))
        Column(Modifier.weight(1f)) {
            Text(account.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            accountDetail(account)?.let { (text, danger) ->
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (danger) colors.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!selected) {
            IconButton(onClick = onForget, enabled = enabled) {
                Icon(Icons.Rounded.Close, contentDescription = "Remove ${account.label}", tint = colors.faint)
            }
        }
    }
}

/** "Claude Max · Acme" plus how the saved sign-in stands; true when it needs attention. */
internal fun accountDetail(a: ClaudeAccount, now: Long = System.currentTimeMillis()): Pair<String, Boolean>? {
    val parts = listOfNotNull(a.plan, a.org?.takeIf { org -> a.email == null || !org.contains(a.email) })
    val base = parts.joinToString(" · ")
    val exp = a.signInExpiresAt
    val (note, danger) = when {
        a.expired -> "Sign-in expired: remove it and add it again" to true
        a.current -> "In use" to false
        exp != null && exp - now < 3 * DAY_MS -> "Sign-in runs out ${if (exp - now < DAY_MS) "today" else "in ${(exp - now) / DAY_MS} days"}" to true
        else -> null to false
    }
    val text = listOfNotNull(base.ifEmpty { null }, note).joinToString(" · ")
    return text.ifEmpty { null }?.let { it to danger }
}
