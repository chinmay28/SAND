package com.sandvault.app.phone

import android.app.Activity
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sandvault.app.ConfigStore
import com.sandvault.app.Downloads
import com.sandvault.app.Sharing
import com.sandvault.app.core.ModeSwitch
import com.sandvault.app.core.vault.Entry
import com.sandvault.app.core.vault.Mime
import com.sandvault.app.core.vault.Paths
import com.sandvault.app.core.vault.Scheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** Bytes as the web shows them. */
fun formatBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n.toDouble() / 1024
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(Locale.ROOT, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseScreen(model: PhoneModel, onAccounts: () -> Unit, onAbout: () -> Unit, onSwitch: () -> Unit) {
    val context = LocalContext.current
    val config = remember { ConfigStore(context) }
    val snack = remember { SnackbarHostState() }
    var menu by remember { mutableStateOf(false) }
    var newFolder by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    var picked by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) picked = uris }

    LaunchedEffect(model.message) { model.message?.let { snack.showSnackbar(it); model.message = null } }
    LaunchedEffect(model.problem) { model.problem?.let { snack.showSnackbar(it); model.problem = null } }
    BackHandler(enabled = model.dir != "/") { model.open(Paths.parent(model.dir)) }

    Scaffold(
        containerColor = Sand.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Sand.bg),
                title = {
                    Column {
                        Text("SAND Vault", style = MaterialTheme.typography.titleLarge)
                        // The mode, always visible.
                        Text(ModeSwitch.badge(config.load(), config.machineName()), fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Sand.accent)
                    }
                },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Menu") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("New folder") }, onClick = { menu = false; newFolder = true })
                        DropdownMenuItem(text = { Text("Accounts") }, onClick = { menu = false; onAccounts() })
                        DropdownMenuItem(text = { Text("Sync the index") }, onClick = { menu = false; model.syncIndex() })
                        if (model.dir != "/" && model.listing?.let { it.files.isEmpty() && it.folders.isEmpty() } == true) {
                            DropdownMenuItem(text = { Text("Remove this empty folder") }, onClick = {
                                menu = false; val d = model.dir; model.open(Paths.parent(d)); model.removeFolder(d)
                            })
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(ModeSwitch.label(config.load())) }, onClick = { menu = false; onSwitch() })
                        DropdownMenuItem(text = { Text("About") }, onClick = { menu = false; onAbout() })
                        DropdownMenuItem(text = { Text("Lock") }, onClick = { menu = false; model.lock() })
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { pick.launch(arrayOf("*/*")) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Upload") },
                containerColor = Sand.accent, contentColor = Sand.bg,
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Breadcrumbs(model.dir) { model.open(it) }
            for (t in model.transfers) TransferRow(t)
            model.busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(it, color = Sand.textDim, modifier = Modifier.padding(horizontal = 16.dp)) }
            val listing = model.listing
            if (listing == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (listing.folders.isEmpty() && listing.files.isEmpty()) {
                EmptyFolder(model.accounts.isEmpty(), onAccounts)
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(listing.folders, key = { "d:$it" }) { name ->
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Sand.bg),
                            leadingContent = { Text("▸", color = Sand.accent, fontFamily = FontFamily.Monospace) },
                            headlineContent = { Text(name, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.clickable { model.open(Paths.join(listing.dir, name)) },
                        )
                    }
                    items(listing.files, key = { it.id }) { e ->
                        FileRow(e, model) { selected = e }
                    }
                    item { Spacer(Modifier.height(96.dp)) }
                }
            }
        }
    }

    if (newFolder) NameDialog("New folder", "", onDismiss = { newFolder = false }) { model.mkdir(it); newFolder = false }
    if (picked.isNotEmpty()) UploadDialog(model, picked.size, onDismiss = { picked = emptyList() }) { ids, scheme ->
        model.upload(picked, ids, scheme); picked = emptyList()
    }
    selected?.let { e -> FileSheet(model, e, onDismiss = { selected = null }) }
}

@Composable
private fun Breadcrumbs(dir: String, open: (String) -> Unit) {
    val parts = dir.trim('/').split('/').filter { it.isNotEmpty() }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("/", color = Sand.accent, fontFamily = FontFamily.Monospace, modifier = Modifier.clickable { open("/") }.padding(4.dp))
        var path = ""
        for (p in parts) {
            path += "/$p"
            val target = path
            Text(p, color = if (target == dir) Sand.text else Sand.textDim, fontFamily = FontFamily.Monospace,
                modifier = Modifier.clickable { open(target) }.padding(4.dp))
            Text("/", color = Sand.textMuted, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun EmptyFolder(noAccounts: Boolean, onAccounts: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (noAccounts) "Connect your clouds first." else "Nothing here yet.", style = MaterialTheme.typography.titleMedium)
        Text(
            if (noAccounts) "Every file is cut into shards and spread over the accounts you connect: three accounts give 2-of-3, any two of which rebuild it."
            else "Upload a file and it is compressed, cut into shards, sealed and spread across your clouds.",
            color = Sand.textDim, modifier = Modifier.padding(top = 8.dp),
        )
        if (noAccounts) TextButton(onClick = onAccounts) { Text("Accounts") }
    }
}

@Composable
private fun TransferRow(t: PhoneModel.Transfer) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text((if (t.upload) "↑ " else "↓ ") + t.name, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        LinearProgressIndicator(progress = { if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun FileRow(e: Entry, model: PhoneModel, onClick: () -> Unit) {
    val colors = model.accounts.associate { it.config.id to Sand.accountColor(it.config.id, it.config.color) }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Sand.bg),
        headlineContent = { Text(e.name, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${formatBytes(e.size)} · ${e.scheme}", color = Sand.textMuted, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                // A part badge per shard in its account's colour, as on the web.
                for (s in e.shards.sortedBy { it.part }) {
                    Box(
                        Modifier.padding(end = 3.dp).background(colors[s.providerId] ?: Sand.textMuted, RoundedCornerShape(3.dp)).padding(horizontal = 4.dp),
                    ) { Text("${s.part}", color = Sand.bg, fontSize = 10.sp, fontFamily = FontFamily.Monospace) }
                }
                if (!e.recoverable) Text(" short", color = Sand.error, fontSize = 12.sp)
            }
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileSheet(model: PhoneModel, e: Entry, onDismiss: () -> Unit) {
    val activity = LocalContext.current as Activity
    var rename by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Sand.surface) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(e.name, style = MaterialTheme.typography.titleMedium)
            Text("${formatBytes(e.size)} · ${e.scheme} · ${e.redundancy} of ${e.scheme.total} shards stored", color = Sand.textDim, fontSize = 12.sp)
            Text(e.shards.sortedBy { it.part }.joinToString { "${it.part}: ${it.providerName}" }, color = Sand.textMuted, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            if (Mime.isImage(e.name, e.mime)) SheetAction("Preview") { preview = true }
            SheetAction("Save to Downloads") {
                onDismiss()
                model.fetch(e) { f ->
                    val name = withContext(Dispatchers.IO) { f.inputStream().use { Downloads.save(activity, it, e.name, e.mime) } }
                    model.message = "Saved $name to Downloads/SAND Vault"
                }
            }
            SheetAction("Share") {
                onDismiss()
                model.fetch(e) { f ->
                    val staged = withContext(Dispatchers.IO) {
                        val copy = java.io.File(f.parentFile, f.name + ".share")
                        f.copyTo(copy, overwrite = true)
                        Sharing.stage(activity, copy, e.name, e.mime.substringBefore(';'))
                    }
                    Sharing.open(activity, listOf(staged), e.name, "", "")
                }
            }
            SheetAction("Rename") { rename = true }
            SheetAction("Delete", danger = true) { confirmDelete = true }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (rename) NameDialog("Rename", e.name, onDismiss = { rename = false }) { model.rename(e, it); rename = false; onDismiss() }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${e.name}?") },
            text = { Text("Its parts are erased from every account that holds them. This cannot be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDismiss(); model.delete(e) }) { Text("Delete", color = Sand.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
    if (preview) ImagePreview(model, e) { preview = false }
}

@Composable
private fun SheetAction(label: String, danger: Boolean = false, onClick: () -> Unit) {
    Text(label, color = if (danger) Sand.error else Sand.text, fontFamily = FontFamily.Monospace,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp))
}

/** An image, rebuilt in memory and shown; nothing is written outside the app's cache. */
@Composable
private fun ImagePreview(model: PhoneModel, e: Entry, onDismiss: () -> Unit) {
    var bitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(e.id) {
        if (e.size > 64L shl 20) { failed = "Too large to preview on the phone; save it to Downloads instead."; return@LaunchedEffect }
        model.fetch(e) { f ->
            bitmap = withContext(Dispatchers.IO) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
                BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
            }
            if (bitmap == null) failed = "This image could not be decoded."
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Box(Modifier.fillMaxWidth().height(360.dp), contentAlignment = Alignment.Center) {
                val b = bitmap
                when {
                    b != null -> Image(b.asImageBitmap(), contentDescription = e.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                    failed != null -> Text(failed!!, color = Sand.textDim)
                    else -> LinearProgressIndicator()
                }
            }
        },
    )
}

@Composable
fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, textStyle = Mono) },
        confirmButton = { TextButton(onClick = { onDone(name.trim()) }, enabled = name.isNotBlank() && !name.contains('/')) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The upload form's placement: which clouds (none chosen means the vault's
 * default, or three at random), and which k-of-n to cut with.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun UploadDialog(model: PhoneModel, count: Int, onDismiss: () -> Unit, onUpload: (List<String>, Scheme?) -> Unit) {
    val reachable = model.accounts.filter { it.reachable }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var scheme by remember { mutableStateOf<Scheme?>(null) }
    val choices = Scheme.choicesFor(chosen.size.takeIf { it > 0 } ?: 3)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload $count file(s)") },
        text = {
            Column {
                if (reachable.isEmpty()) {
                    Text("No account this phone can reach. Connect one under Accounts.", color = Sand.error)
                    return@Column
                }
                Text("Clouds", style = MaterialTheme.typography.labelLarge)
                Text(if (chosen.isEmpty()) "None chosen: the vault's default, or three picked for each file." else "${chosen.size} chosen.",
                    color = Sand.textDim, fontSize = 12.sp)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (a in reachable) {
                        FilterChip(
                            selected = a.config.id in chosen,
                            onClick = { chosen = if (a.config.id in chosen) chosen - a.config.id else chosen + a.config.id; scheme = null },
                            label = { Text(a.config.name, fontFamily = FontFamily.Monospace) },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("Code", style = MaterialTheme.typography.labelLarge)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = scheme == null, onClick = { scheme = null }, label = { Text("automatic") })
                    for (s in choices.take(8)) {
                        FilterChip(selected = scheme == s, onClick = { scheme = s }, label = { Text(s.toString(), fontFamily = FontFamily.Monospace) })
                    }
                }
                val s = scheme ?: Scheme.forAccounts(chosen.size.takeIf { it > 0 } ?: 3)
                if (s != null) {
                    Text("$s: any ${s.data} of ${s.total} shards rebuild a file; ${s.tolerance} account(s) can go dark.", color = Sand.textDim, fontSize = 12.sp)
                } else {
                    Text("${chosen.size} clouds name no code on their own — pick one, or choose a multiple of three.", color = Sand.warn, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            val ok = reachable.isNotEmpty() && (chosen.isEmpty() || scheme != null || Scheme.forAccounts(chosen.size) != null)
            TextButton(onClick = { onUpload(chosen.toList(), scheme) }, enabled = ok) { Text("Upload") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
