package app.tether.ui.chat.render

import android.content.ActivityNotFoundException
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.tether.LocalAppContainer
import app.tether.core.RemoteFiles
import app.tether.ui.components.SecondaryButton
import app.tether.ui.components.TransferBar
import app.tether.ui.theme.Mono
import app.tether.ui.theme.TetherTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Files on the session's machine the chat can show: [open] takes a path as Claude wrote it (relative to
 * [base], the session's folder) and opens it full screen; [files] reads it over SFTP.
 *
 * A file name is a link only once its file is found ([linkable]): the text on screen says which names it
 * shows ([want]), and [keepChecking] looks them up, again every few seconds for the ones still missing,
 * so a file Claude names before writing it becomes a link once it's there. Used on the main thread.
 */
@Stable
class ChatFiles(val files: RemoteFiles, val base: String?, val open: (String) -> Unit) {
    fun resolve(path: String): String? = FilePreview.resolve(path, base)

    private val checks = FileChecks()
    private val found = mutableStateMapOf<String, Boolean>()
    private val wanted = HashMap<String, Int>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** True once the file [raw] names is found on the machine; a read the caller recomposes on. */
    fun linkable(raw: String): Boolean = resolve(raw)?.let { found[it] } == true

    /** Text on screen names [raws] (as [FilePreview.linkTargets] gives them); undo with [unwant]. */
    fun want(raws: Collection<String>) {
        for (p in raws.mapNotNull(::resolve)) wanted[p] = (wanted[p] ?: 0) + 1
        wake.trySend(Unit)
    }

    fun unwant(raws: Collection<String>) {
        for (p in raws.mapNotNull(::resolve)) {
            val n = (wanted[p] ?: 0) - 1
            if (n > 0) wanted[p] = n else wanted.remove(p)
        }
    }

    /** Looks up the names on screen, in one batch, until cancelled. */
    suspend fun keepChecking() {
        while (true) {
            val due = checks.due(wanted.keys.toList(), now())
            if (due.isNotEmpty()) {
                try {
                    val present = files.existing(due)
                    checks.record(due, present, now())
                    for (p in present) found[p] = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    checks.failed(due, now())
                }
            }
            withTimeoutOrNull(1_000) { wake.receive() }
        }
    }

    private fun now(): Long = System.nanoTime() / 1_000_000
}

/** Present inside a session's chat (null elsewhere: paths stay plain text, `![](path)` stays a link). */
val LocalChatFiles = compositionLocalOf<ChatFiles?> { null }

/**
 * Lets [content] show the images and Markdown files Claude points at: a tap on such a path opens it in a
 * viewer here, `![alt](path)` shows the picture inline. Other links go to the app's own handler. With no
 * [files] (no machine to read from) [content] is left as it is.
 */
@Composable
fun FileLinkHost(files: RemoteFiles?, base: String?, content: @Composable () -> Unit) {
    if (files == null) {
        content()
        return
    }
    val outer = LocalUriHandler.current
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }
    val chat = remember(files, base) {
        ChatFiles(files, base) { raw -> FilePreview.resolve(raw, base)?.let { viewing = it } }
    }
    val handler = remember(outer, chat) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val path = FilePreview.fromLink(uri)
                if (path != null) chat.open(path) else outer.openUri(uri)
            }
        }
    }
    // Only while the app is on screen: in the background nobody sees the links.
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(chat, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { chat.keepChecking() } }
    CompositionLocalProvider(LocalUriHandler provides handler, LocalChatFiles provides chat) { content() }
    viewing?.let { path -> FileViewerDialog(path, files, onDismiss = { viewing = null }) }
}

// ───────────────────────────── Loading ─────────────────────────────

private sealed interface Loaded {
    data object Loading : Loaded
    data class Failed(val message: String) : Loaded
    class Picture(val bitmap: ImageBitmap) : Loaded
    data class Markdown(val text: String) : Loaded
    class PlainText(val text: String, val rows: List<TextRow>) : Loaded
}

@Composable
private fun rememberRemoteFile(files: RemoteFiles, path: String, kind: PreviewKind, maxPx: Int, fresh: Boolean, reload: Int): Loaded {
    val state by produceState<Loaded>(Loaded.Loading, files, path, reload) {
        value = Loaded.Loading
        value = try {
            withContext(Dispatchers.IO) {
                when (kind) {
                    PreviewKind.IMAGE -> {
                        val f = files.fetch(path, FilePreview.MAX_IMAGE_BYTES, fresh = fresh || reload > 0)
                        decodeBitmap(f, maxPx)?.let { Loaded.Picture(it) } ?: Loaded.Failed("Not an image Tether can show")
                    }
                    PreviewKind.MARKDOWN -> {
                        val f = files.fetch(path, FilePreview.MAX_MARKDOWN_BYTES, fresh = true)
                        Loaded.Markdown(f.readText())
                    }
                    PreviewKind.TEXT -> {
                        val f = files.fetch(path, FilePreview.MAX_TEXT_BYTES, fresh = true)
                        // Any file can be opened here (a .env, a key): don't leave a copy on the phone.
                        val bytes = try { f.readBytes() } finally { f.delete() }
                        val text = FileText.decode(bytes)
                        if (text == null) Loaded.Failed("It's not a text file")
                        else Loaded.PlainText(text, FileText.rows(text, SyntaxHighlighter.languageForPath(path)))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Loaded.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Couldn't read the file")
        }
    }
    return state
}

/** Decodes [file], downscaled by powers of two so its longer side is at most about [maxPx]. */
private fun decodeBitmap(file: File, maxPx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.path, opts)?.asImageBitmap()
}

// ───────────────────────────── Inline picture ─────────────────────────────

/** A picture from the machine inside Claude's reply; tap opens it full screen. */
@Composable
internal fun InlineRemoteImage(path: String, caption: String?, modifier: Modifier = Modifier) {
    val chat = LocalChatFiles.current ?: return
    val resolved = remember(chat, path) { chat.resolve(path) } ?: return
    val c = TetherTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val loaded = rememberRemoteFile(chat.files, resolved, PreviewKind.IMAGE, maxPx = 1280, fresh = false, reload = 0)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, c.hairline, shape)
                .background(c.codeBg)
                .clickable { chat.open(resolved) },
            contentAlignment = Alignment.Center,
        ) {
            when (loaded) {
                Loaded.Loading -> Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = c.clay)
                }
                is Loaded.Picture -> Image(
                    bitmap = loaded.bitmap,
                    contentDescription = caption ?: FilePreview.name(resolved),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                )
                is Loaded.Failed -> Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.BrokenImage, null, tint = c.faint, modifier = Modifier.size(18.dp))
                    Text(
                        "Couldn't show ${FilePreview.name(resolved)} — ${loaded.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is Loaded.Markdown, is Loaded.PlainText -> Unit
            }
        }
        val label = caption ?: FilePreview.name(resolved)
        Text(label, style = MaterialTheme.typography.labelSmall, color = c.faint, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

// ───────────────────────────── Full-screen viewer ─────────────────────────────

/** [path] (already resolved) full screen: a zoomable picture, the Markdown file rendered (source on tap), or text. */
@Composable
internal fun FileViewerDialog(path: String, files: RemoteFiles, onDismiss: () -> Unit) {
    val kind = FilePreview.viewKind(path)
    var reload by remember(path) { mutableIntStateOf(0) }
    var source by remember(path) { mutableStateOf(false) }
    val transfers = LocalAppContainer.current.transfers
    val transfer by transfers.current.collectAsStateWithLifecycle()
    val busy = transfer?.running == true
    val context = LocalContext.current
    // No MIME type: with one, the picker may add an ending of its own to the name.
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) transfers.download(files, path, uri)
    }
    val save: () -> Unit = {
        try {
            saver.launch(FilePreview.name(path))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "This phone has no file picker", Toast.LENGTH_LONG).show()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars))) {
                val loaded = rememberRemoteFile(files, path, kind, maxPx = 4096, fresh = true, reload = reload)
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = "Close") }
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(FilePreview.name(path), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            path,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                            color = TetherTheme.colors.faint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (kind == PreviewKind.MARKDOWN) {
                        IconButton(onClick = { source = !source }) {
                            Icon(if (source) Icons.AutoMirrored.Rounded.Article else Icons.Rounded.Code, contentDescription = if (source) "Show rendered" else "Show source")
                        }
                    }
                    (loaded as? Loaded.PlainText)?.text?.takeIf { it.isNotEmpty() && it.length <= MAX_COPY_CHARS }?.let { text ->
                        CopyButton(text = { text }, showLabel = false)
                    }
                    IconButton(onClick = save, enabled = !busy) { Icon(Icons.Rounded.Download, contentDescription = "Download") }
                    IconButton(onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, contentDescription = "Reload") }
                }
                TransferBar()
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when (loaded) {
                        Loaded.Loading -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp, color = TetherTheme.colors.clay)
                        is Loaded.Failed -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                            Icon(Icons.Rounded.BrokenImage, null, tint = TetherTheme.colors.faint, modifier = Modifier.size(36.dp))
                            Text(
                                "Couldn't open this file",
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                            Text(
                                loaded.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            SecondaryButton("Download", onClick = save, enabled = !busy, icon = Icons.Rounded.Download, modifier = Modifier.padding(top = 16.dp))
                        }
                        is Loaded.Picture -> ZoomableImage(loaded.bitmap, FilePreview.name(path))
                        is Loaded.PlainText -> TextFile(loaded.rows)
                        is Loaded.Markdown -> {
                            // Links inside the file are relative to the file's own folder.
                            FileLinkHost(files, base = FilePreview.parent(path)) {
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)) {
                                    if (source) CodeView(loaded.text, language = "markdown", collapseAt = Int.MAX_VALUE, stateKey = "file-source:$path")
                                    else MarkdownContent(loaded.text)
                                    Box(Modifier.height(24.dp).width(1.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The clipboard goes through a Binder call, which fails past about 1 MB (two bytes a character). */
private const val MAX_COPY_CHARS = 200_000

/** A text file, one lazy row per line, so a long log opens as fast as a short one. Long lines wrap. */
@Composable
private fun TextFile(rows: List<TextRow>) {
    val c = TetherTheme.colors
    if (rows.isEmpty()) {
        Text("This file is empty", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val style = codeStyle(small = true)
    val digits = rows.last { it.number != null }.number.toString().length
    val measurer = rememberTextMeasurer()
    val gutter = with(LocalDensity.current) { measurer.measure("0".repeat(digits), style).size.width.toDp() } + 1.dp
    SelectionContainer(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().background(c.codeBg), contentPadding = PaddingValues(top = 12.dp, bottom = 48.dp)) {
            items(rows) { row ->
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 14.dp)) {
                    DisableSelection {
                        Text(
                            row.number?.toString().orEmpty(),
                            style = style.copy(color = c.faint.copy(alpha = 0.7f), textAlign = TextAlign.End),
                            softWrap = false,
                            modifier = Modifier.width(gutter),
                        )
                    }
                    Text(
                        remember(row, c) {
                            AnnotatedString(row.text, row.spans.map { AnnotatedString.Range(synSpanStyle(it.kind, c), it.start, it.end) })
                        },
                        style = style,
                        modifier = Modifier.weight(1f).padding(start = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ZoomableImage(bitmap: ImageBitmap, description: String) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    Image(
        bitmap = bitmap,
        contentDescription = description,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(bitmap) {
                detectTapGestures(onDoubleTap = {
                    if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                })
            }
            .pointerInput(bitmap) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 8f)
                    offset = if (scale == 1f) Offset.Zero else offset + pan * scale
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
    )
}
