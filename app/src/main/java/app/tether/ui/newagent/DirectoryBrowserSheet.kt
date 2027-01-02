package app.tether.ui.newagent

import android.content.ActivityNotFoundException
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tether.LocalAppContainer
import app.tether.core.DirEntry
import app.tether.core.DirListing
import app.tether.core.RemoteFiles
import app.tether.remote.UploadFile
import app.tether.remote.UploadNames
import app.tether.ui.components.Hairline
import app.tether.ui.components.PrimaryButton
import app.tether.ui.components.SecondaryButton
import app.tether.ui.components.TransferBar
import app.tether.ui.components.prettyPath
import app.tether.ui.components.projectName
import app.tether.ui.components.rememberHaptics
import app.tether.ui.home.ErrorCard
import app.tether.ui.home.IconTile
import app.tether.ui.home.Loadable
import app.tether.ui.home.MiniBadge
import app.tether.ui.home.SkeletonListRow
import app.tether.ui.home.attempt
import app.tether.ui.home.humanMessage
import app.tether.ui.theme.Space
import app.tether.ui.theme.TetherTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Crumb(val label: String, val path: String)

private fun crumbsFor(path: String, home: String?): List<Crumb> {
    val homeRoot = home?.takeIf { it.length > 1 && (path == it || path.startsWith("$it/")) }
        ?: Regex("^/(home|Users)/[^/]+").find(path)?.value
    val out = mutableListOf<Crumb>()
    val rest: String
    if (homeRoot != null && (path == homeRoot || path.startsWith("$homeRoot/"))) {
        out += Crumb("~", homeRoot)
        rest = path.removePrefix(homeRoot)
    } else {
        out += Crumb("/", "/")
        rest = path
    }
    var acc = out.last().path.trimEnd('/')
    rest.split('/').filter { it.isNotEmpty() }.forEach { seg ->
        acc = "$acc/$seg"
        out += Crumb(seg, acc)
    }
    return out
}

/**
 * Remote folder picker over `ClaudeRemote.listDir`: breadcrumb, folders first, git repos badged,
 * up / home, quick filter for long directories, and a sticky "Use this folder" ([onPick]).
 *
 * With [onOpenFile] it browses files instead: hidden entries are listed too, files are tappable and show
 * their size. The sheet stays open under whatever shows the file. With [files] the phone's files can be
 * uploaded to the folder shown.
 */
@Composable
fun DirectoryBrowserSheet(
    connectionId: String,
    machineName: String,
    startPath: String?,
    onDismiss: () -> Unit,
    title: String = "Choose a folder",
    onOpenFile: ((String) -> Unit)? = null,
    files: RemoteFiles? = null,
    onPick: ((String) -> Unit)? = null,
) {
    val remote = LocalAppContainer.current.remote
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()

    var path by rememberSaveable { mutableStateOf(startPath) }
    var reload by remember { mutableIntStateOf(0) }
    var listing by remember { mutableStateOf<Loadable<DirListing>>(Loadable.Loading) }
    var lastGood by remember { mutableStateOf<DirListing?>(null) }
    var home by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf("") }

    val uploads by LocalAppContainer.current.transfers.uploads.collectAsStateWithLifecycle()

    LaunchedEffect(connectionId, path, reload, uploads) {
        listing = Loadable.Loading
        filter = ""
        val requested = path
        listing = attempt { remote.listDir(connectionId, requested, all = onOpenFile != null) }.fold(
            onSuccess = { l ->
                if (requested == null) home = l.path
                lastGood = l
                Loadable.Ready(l)
            },
            onFailure = { Loadable.Failed(it.humanMessage()) },
        )
    }

    fun close(then: () -> Unit) {
        scope.launch { sheetState.hide() }.invokeOnCompletion { then() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f)) {
            // Title row
            Row(Modifier.fillMaxWidth().padding(start = Space.gutter, end = Space.sm), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    Text("on $machineName", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { haptics.tick(); path = null }) {
                    Icon(Icons.Rounded.Home, contentDescription = "Home folder")
                }
                IconButton(onClick = { close(onDismiss) }) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close")
                }
            }

            // Breadcrumb
            val shownPath = (listing as? Loadable.Ready)?.value?.path ?: path ?: lastGood?.path
            val crumbs = remember(shownPath, home) { shownPath?.let { crumbsFor(it, home) } ?: listOf(Crumb("~", "")) }
            val crumbState = rememberLazyListState()
            LaunchedEffect(crumbs.size) { if (crumbs.isNotEmpty()) crumbState.animateScrollToItem(crumbs.lastIndex) }
            LazyRow(
                state = crumbState,
                contentPadding = PaddingValues(horizontal = Space.gutter, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(crumbs, key = { i, c -> "$i:${c.path}" }) { i, c ->
                    val last = i == crumbs.lastIndex
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (i > 0) Icon(Icons.Rounded.ChevronRight, null, tint = TetherTheme.colors.faint, modifier = Modifier.size(16.dp))
                        Text(
                            c.label,
                            style = TetherTheme.type.mono.copy(fontWeight = if (last) FontWeight.Medium else FontWeight.Normal),
                            color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .then(if (!last && c.path.isNotEmpty()) Modifier.clickable { haptics.tick(); path = c.path } else Modifier)
                                .background(if (last) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow)
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            val ready = (listing as? Loadable.Ready)?.value
            if (ready != null && ready.entries.size > 14) {
                FilterField(filter, { filter = it }, Modifier.padding(horizontal = Space.gutter, vertical = Space.xs))
            }
            Hairline()

            Box(Modifier.weight(1f).fillMaxWidth()) {
                AnimatedContent(
                    targetState = listing,
                    contentKey = { it::class },
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "dir",
                ) { l ->
                    when (l) {
                        Loadable.Loading -> Column(Modifier.fillMaxSize()) { repeat(7) { SkeletonListRow(Modifier.padding(horizontal = Space.xs)) } }
                        is Loadable.Failed -> Column(Modifier.fillMaxSize().padding(Space.gutter)) {
                            ErrorCard(
                                title = "Couldn't open this folder",
                                message = l.message,
                                onRetry = { reload++ },
                            )
                            if (path != null) {
                                Spacer(Modifier.height(Space.md))
                                SecondaryButton("Go to home folder", onClick = { path = null }, icon = Icons.Rounded.Home, modifier = Modifier.fillMaxWidth())
                            }
                        }
                        is Loadable.Ready -> DirEntries(
                            listing = l.value,
                            filter = filter,
                            onOpen = { e -> haptics.tick(); path = e.path },
                            onOpenFile = onOpenFile?.let { open -> { e -> haptics.tick(); open(e.path) } },
                        )
                    }
                }
            }

            if (files != null) TransferBar()
            Hairline()
            val parent = ready?.parent
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.md),
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SecondaryButton(
                    "Up",
                    onClick = { if (parent != null) path = parent },
                    enabled = parent != null,
                    icon = Icons.Rounded.ArrowUpward,
                )
                if (files != null) UploadButton(files, ready?.path, Modifier.weight(1f))
                if (onPick != null) PrimaryButton(
                    if (ready != null) "Use ${projectName(ready.path).let { if (it.length > 18) "this folder" else "“$it”" }}" else "Use this folder",
                    onClick = {
                        val chosen = ready?.path ?: return@PrimaryButton
                        haptics.confirm()
                        close { onPick(chosen) }
                    },
                    enabled = ready != null,
                    icon = Icons.Rounded.FolderOpen,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Picks files on the phone and copies them to [dir], asking first about names already there. */
@Composable
private fun UploadButton(files: RemoteFiles, dir: String?, modifier: Modifier) {
    val transfers = LocalAppContainer.current.transfers
    val current by transfers.current.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // The folder the picker was opened for; kept while the picker covers the app.
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var clash by remember { mutableStateOf<Clash?>(null) }

    suspend fun taken(to: String, names: Collection<String>): Set<String> {
        val present = files.existing(names.map { UploadNames.join(to, it) })
        return names.filterTo(HashSet()) { UploadNames.join(to, it) in present }
    }

    fun check(block: suspend () -> Unit) {
        scope.launch {
            checking = true
            attempt { block() }.onFailure { Toast.makeText(context, it.humanMessage(), Toast.LENGTH_LONG).show() }
            checking = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val to = target
        if (uris.isEmpty() || to == null) return@rememberLauncherForActivityResult
        check {
            val names = withContext(Dispatchers.IO) { uris.map(transfers::nameOf) }
            // Two picked files of one name must not replace each other.
            val picked = uris.zip(UploadNames.free(names) { emptySet() }, ::UploadFile)
            val there = taken(to, picked.map { it.name })
            if (there.isEmpty()) transfers.upload(files, to, picked, replace = false)
            else clash = Clash(to, picked, there.sorted())
        }
    }
    PrimaryButton(
        "Upload here",
        onClick = {
            target = dir
            try {
                picker.launch(arrayOf("*/*"))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, "This phone has no file picker", Toast.LENGTH_LONG).show()
            }
        },
        enabled = dir != null && !checking && current?.running != true,
        icon = Icons.Rounded.Upload,
        modifier = modifier,
    )
    clash?.let { c ->
        val one = c.names.size == 1
        AlertDialog(
            onDismissRequest = { clash = null },
            title = { Text(if (one) "Replace ${c.names[0]}?" else "Replace ${c.names.size} files?") },
            text = {
                Text(
                    if (one) "${prettyPath(c.dir)} already has a file with this name. Replacing it can't be undone."
                    else "${prettyPath(c.dir)} already has ${c.names.take(5).joinToString(", ")}${if (c.names.size > 5) "…" else ""}. Replacing them can't be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = { clash = null; transfers.upload(files, c.dir, c.picked, replace = true) }) {
                    Text("Replace", color = TetherTheme.colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { clash = null }) { Text("Cancel") }
                TextButton(onClick = {
                    clash = null
                    check {
                        val names = UploadNames.free(c.picked.map { it.name }) { taken(c.dir, it) }
                        transfers.upload(files, c.dir, c.picked.zip(names) { f, n -> f.copy(name = n) }, replace = false)
                    }
                }) { Text("Keep both") }
            },
        )
    }
}

/** Picked files of which [names] are already in [dir]. */
private class Clash(val dir: String, val picked: List<UploadFile>, val names: List<String>)

@Composable
private fun DirEntries(listing: DirListing, filter: String, onOpen: (DirEntry) -> Unit, onOpenFile: ((DirEntry) -> Unit)?) {
    val entries = remember(listing, filter) {
        val q = filter.trim()
        listing.entries
            .filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
            .sortedWith(compareBy<DirEntry> { !it.isDir }.thenBy { it.name.lowercase() })
    }
    val listState = rememberLazyListState()
    val context = LocalContext.current
    if (entries.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(Space.xxl), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            IconTile(Icons.Rounded.FolderOpen, TetherTheme.colors.faint, size = 48.dp)
            Spacer(Modifier.height(Space.md))
            Text(
                if (filter.isBlank()) "This folder is empty" else "Nothing matches “$filter”",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (filter.isBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(prettyPath(listing.path), style = TetherTheme.type.monoSmall, color = TetherTheme.colors.faint)
            }
        }
        return
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = Space.xs)) {
        items(entries, key = { it.path }) { e ->
            if (e.isDir) {
                Row(
                    Modifier
                        .animateItem()
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(onClickLabel = "Open ${e.name}") { onOpen(e) }
                        .padding(horizontal = Space.gutter, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconTile(Icons.Rounded.Folder, if (e.isGitRepo) TetherTheme.colors.clay else TetherTheme.colors.info, size = 34.dp)
                    Spacer(Modifier.width(14.dp))
                    // Name + badge take all free space (a second weighted spacer would cap the name at half).
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (e.isGitRepo) {
                            Spacer(Modifier.width(8.dp))
                            MiniBadge("git", TetherTheme.colors.clay, mono = true)
                        }
                    }
                    Icon(Icons.Rounded.ChevronRight, null, tint = TetherTheme.colors.faint, modifier = Modifier.size(20.dp))
                }
            } else {
                val open = onOpenFile?.takeIf { !e.isSpecial }
                Row(
                    Modifier
                        .animateItem()
                        .fillMaxWidth()
                        .then(if (open != null) Modifier.heightIn(min = 52.dp).clickable(onClickLabel = "Open ${e.name}") { open(e) } else Modifier)
                        .padding(horizontal = Space.gutter, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, tint = TetherTheme.colors.faint, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(
                        e.name,
                        style = TetherTheme.type.mono,
                        color = if (open != null) MaterialTheme.colorScheme.onSurface else TetherTheme.colors.faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (open != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(Formatter.formatShortFileSize(context, e.size), style = MaterialTheme.typography.labelSmall, color = TetherTheme.colors.faint)
                    }
                }
            }
        }
        if (listing.total > listing.entries.size) item(key = "cut") {
            Text(
                "Showing the first ${listing.entries.size} of ${listing.total}",
                style = MaterialTheme.typography.bodySmall,
                color = TetherTheme.colors.faint,
                modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.md),
            )
        }
    }
}

@Composable
private fun FilterField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, TetherTheme.colors.hairline, shape)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, null, tint = TetherTheme.colors.faint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text("Filter", style = MaterialTheme.typography.bodyMedium, color = TetherTheme.colors.faint)
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(TetherTheme.colors.clay),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            IconButton(onClick = { onChange("") }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Clear filter", modifier = Modifier.size(16.dp))
            }
        }
    }
}
