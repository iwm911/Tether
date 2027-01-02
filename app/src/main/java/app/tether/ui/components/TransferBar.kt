package app.tether.ui.components

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tether.LocalAppContainer
import app.tether.ui.theme.Space
import app.tether.ui.theme.TetherTheme

/** The file copy going on, with a way to stop it, or why the last one failed. Nothing otherwise. */
@Composable
fun TransferBar(modifier: Modifier = Modifier) {
    val transfers = LocalAppContainer.current.transfers
    val current by transfers.current.collectAsStateWithLifecycle()
    val t = current ?: return
    val context = LocalContext.current
    val c = TetherTheme.colors
    Row(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = Space.gutter, end = Space.xs, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val error = t.error
            if (error != null) {
                Text("Failed: $error", style = MaterialTheme.typography.bodySmall, color = c.danger, maxLines = 3, overflow = TextOverflow.Ellipsis)
            } else {
                if (t.total > 0) Text(
                    "${Formatter.formatShortFileSize(context, t.done)} of ${Formatter.formatShortFileSize(context, t.total)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                if (t.total > 0) LinearProgressIndicator(
                    progress = { (t.done.toFloat() / t.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(), color = c.clay, trackColor = c.hairline, drawStopIndicator = {},
                ) else LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.clay, trackColor = c.hairline)
            }
        }
        IconButton(onClick = { if (t.running) transfers.cancel() else transfers.dismiss() }) {
            Icon(Icons.Rounded.Close, contentDescription = if (t.running) "Cancel transfer" else "Dismiss")
        }
    }
}
