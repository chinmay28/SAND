package com.sandvault.app.phone

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sandvault.app.core.vault.OAuth
import com.sandvault.app.core.vault.OAuthCallback
import com.sandvault.app.core.vault.SandCrypto
import com.sandvault.app.core.vault.Stores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountsScreen(model: PhoneModel, onBack: () -> Unit, onAdd: () -> Unit) {
    var remove by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { model.refreshNow() }
    Scaffold(
        containerColor = Sand.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Sand.bg),
                title = { Text("Accounts", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = { TextButton(onClick = onAdd) { Text("Connect") } },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            if (model.accounts.isEmpty()) {
                item { Text("No clouds yet. Connect three, so no one of them holds enough of a file to read it.", color = Sand.textDim, modifier = Modifier.padding(16.dp)) }
            }
            items(model.accounts, key = { it.config.id }) { a ->
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Sand.bg),
                    leadingContent = { Box(Modifier.size(12.dp).background(Sand.accountColor(a.config.id, a.config.color), CircleShape)) },
                    headlineContent = { Text(a.config.name, fontFamily = FontFamily.Monospace) },
                    supportingContent = {
                        Text(
                            Stores.label(a.config.kind) + if (a.reachable) "" else " — not used here: ${a.reason}",
                            color = if (a.reachable) Sand.textDim else Sand.warn, fontSize = 12.sp,
                        )
                    },
                    trailingContent = { TextButton(onClick = { remove = a.config.id }) { Text("Disconnect", color = Sand.textMuted) } },
                )
            }
            item {
                model.busy?.let { Text(it, color = Sand.textDim, modifier = Modifier.padding(16.dp)) }
                model.problem?.let { Text(it, color = Sand.error, modifier = Modifier.padding(16.dp)) }
            }
        }
    }
    remove?.let { id ->
        val name = model.accounts.firstOrNull { it.config.id == id }?.config?.name ?: "this account"
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("Disconnect $name?") },
            text = { Text("Only an account that holds no parts can be disconnected on the phone. Nothing on it is deleted.") },
            confirmButton = { TextButton(onClick = { model.removeAccount(id); remove = null }) { Text("Disconnect") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } },
        )
    }
}

private data class Kind(val kind: String, val label: String, val hint: String)

private val KINDS = listOf(
    Kind("gdrive", "Google Drive", "Sign in with your own Google OAuth app; SAND sees only the files it creates."),
    Kind("dropbox", "Dropbox", "Sign in with your own Dropbox app; parts go in one folder."),
    Kind("s3", "S3-compatible storage", "Amazon S3, Cloudflare R2, Backblaze B2, Wasabi, MinIO…"),
    Kind("webdav", "WebDAV / Nextcloud", "Nextcloud, ownCloud, pCloud, Koofr, Fastmail Files…"),
    Kind("local-picked", "A folder you pick", "A folder on this phone or an SD card, through Android's file picker."),
    Kind("local-app", "A folder in the app", "Private to SAND Vault on this phone; uninstalling the app deletes it."),
)

/** The connect form, per backend, with the server's fields and defaults. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddAccountScreen(model: PhoneModel, onDone: () -> Unit) {
    var kind by remember { mutableStateOf<Kind?>(null) }
    Scaffold(
        containerColor = Sand.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Sand.bg),
                title = { Text(kind?.label ?: "Connect a cloud", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = { IconButton(onClick = { if (kind != null) kind = null else onDone() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
            val k = kind
            if (k == null) {
                for (option in KINDS) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Sand.bg),
                        headlineContent = { Text(option.label, fontFamily = FontFamily.Monospace) },
                        supportingContent = { Text(option.hint, color = Sand.textDim, fontSize = 12.sp) },
                        modifier = Modifier.padding(vertical = 2.dp).clickable { kind = option },
                    )
                }
                Text(
                    "OneDrive, Box, SFTP, Proton Drive and the rest are not in the phone app yet; accounts a server connected stay in the vault and are used where they can be reached.",
                    color = Sand.textMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                when (k.kind) {
                    "gdrive", "dropbox" -> OAuthForm(model, k.kind, onDone)
                    "s3" -> FieldsForm(model, "s3", listOf(
                        Field("bucket", "Bucket"), Field("region", "Region", default = "us-east-1"),
                        Field("access_key_id", "Access key ID"), Field("secret_access_key", "Secret access key", secret = true),
                        Field("endpoint", "Endpoint URL (blank for Amazon S3)", required = false), Field("prefix", "Key prefix", required = false),
                    ), onDone)
                    "webdav" -> FieldsForm(model, "webdav", listOf(
                        Field("url", "WebDAV URL"), Field("username", "Username"), Field("password", "Password or app password", secret = true),
                        Field("prefix", "Folder", default = "sand", required = false),
                    ), onDone)
                    "local-picked" -> PickedFolderForm(model, onDone)
                    "local-app" -> AppFolderForm(model, onDone)
                }
            }
            model.busy?.let { Text(it, color = Sand.textDim, modifier = Modifier.padding(top = 12.dp)) }
            model.problem?.let { Text(it, color = Sand.error, modifier = Modifier.padding(top = 12.dp)) }
        }
    }
}

private data class Field(val key: String, val label: String, val secret: Boolean = false, val default: String = "", val required: Boolean = true)

@Composable
private fun NameField(name: String, onChange: (String) -> Unit) {
    OutlinedTextField(value = name, onValueChange = onChange, label = { Text("Name (as the vault lists it)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun FieldsForm(model: PhoneModel, kind: String, fields: List<Field>, onDone: () -> Unit) {
    var name by remember { mutableStateOf("") }
    val values = remember { androidx.compose.runtime.mutableStateMapOf<String, String>().apply { fields.forEach { put(it.key, it.default) } } }
    NameField(name) { name = it }
    for (f in fields) {
        OutlinedTextField(
            value = values[f.key].orEmpty(), onValueChange = { values[f.key] = it.trim() }, singleLine = true,
            label = { Text(f.label) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            visualTransformation = if (f.secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        )
    }
    Spacer(Modifier.height(12.dp))
    val ready = fields.all { !it.required || values[it.key].orEmpty().isNotBlank() } && model.busy == null
    Button(onClick = { model.addAccount(kind, name, values.filterValues { it.isNotEmpty() }, onDone) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
        Text("Connect")
    }
}

@Composable
private fun AppFolderForm(model: PhoneModel, onDone: () -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    Text("A folder inside the app's private storage. It is gone if the app is uninstalled, so pair it with two clouds.", color = Sand.textDim)
    NameField(name) { name = it }
    Spacer(Modifier.height(12.dp))
    Button(onClick = {
        val root = PhoneVault.localRoot(context).apply { mkdirs() }
        val dir = File(root, (name.ifBlank { "phone" }).replace(Regex("[^A-Za-z0-9._-]"), "_") + "-" + SandCrypto.randomBytes(3).joinToString("") { "%02x".format(it) })
        model.addAccount("local", name.ifBlank { "This phone" }, mapOf("path" to dir.absolutePath), onDone)
    }, enabled = model.busy == null, modifier = Modifier.fillMaxWidth()) { Text("Connect") }
}

@Composable
private fun PickedFolderForm(model: PhoneModel, onDone: () -> Unit) {
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var tree by remember { mutableStateOf<Uri?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            tree = uri
        }
    }
    Text("A folder Android's file picker gives the app: internal storage, an SD card, a USB drive.", color = Sand.textDim)
    NameField(name) { name = it }
    OutlinedButton(onClick = { pick.launch(null) }, modifier = Modifier.padding(top = 8.dp)) { Text(tree?.lastPathSegment ?: "Choose the folder") }
    Spacer(Modifier.height(12.dp))
    Button(onClick = { model.addAccount("local", name, mapOf("path" to tree.toString()), onDone) }, enabled = tree != null && model.busy == null, modifier = Modifier.fillMaxWidth()) {
        Text("Connect")
    }
}

/**
 * Google Drive and Dropbox: the person's own OAuth app (no client ID ships
 * with SAND, as on the server), a sign-in in the phone's browser, and the
 * redirect caught on 127.0.0.1 — or pasted, where the browser could not reach it.
 */
@Composable
private fun OAuthForm(model: PhoneModel, kind: String, onDone: () -> Unit) {
    val spec = OAuth.spec(kind)!!
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("sand") }
    var waiting by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var flow by remember { mutableStateOf<Flow?>(null) }
    DisposableEffect(Unit) { onDispose { flow?.callback?.close() } }

    fun finish(query: Map<String, String>, f: Flow) {
        scope.launch {
            try {
                query["error"]?.let { throw IllegalStateException(query["error_description"] ?: it) }
                require(query["state"] == f.state) { "that address belongs to a different sign-in — start again" }
                val code = query["code"] ?: throw IllegalStateException("the provider sent no authorization code")
                val tok = withContext(Dispatchers.IO) {
                    OAuth.exchange(Stores.defaultClient(), spec, f.clientId, f.secret, code, f.redirect, f.verifier)
                }
                val options = OAuth.options(spec, f.clientId, f.secret, tok).toMutableMap()
                if (kind == "dropbox") options["prefix"] = folder else options["folder"] = folder
                model.addAccount(kind, name, options, onDone)
            } catch (e: Exception) {
                model.problem = e.message
            } finally {
                waiting = false
                f.callback?.close()
            }
        }
    }

    val label = if (kind == "gdrive") "OAuth client ID" else "App key"
    Text(
        if (kind == "gdrive") "Create an OAuth client in the Google Cloud console (APIs & Services › Credentials), enable the Drive API, and add this redirect URI to it:"
        else "Create an app at dropbox.com/developers with access to its own app folder, tick files.content.read and files.content.write, and add this redirect URI:",
        color = Sand.textDim,
    )
    Text(OAuth.REDIRECT_URI, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Sand.accent, modifier = Modifier.padding(vertical = 6.dp))
    NameField(name) { name = it }
    OutlinedTextField(value = clientId, onValueChange = { clientId = it.trim() }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = secret, onValueChange = { secret = it.trim() }, label = { Text(if (kind == "gdrive") "OAuth client secret" else "App secret") },
        singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = folder, onValueChange = { folder = it.trim() }, label = { Text("Folder") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(12.dp))
    Button(
        enabled = clientId.isNotBlank() && secret.isNotBlank() && !waiting && model.busy == null,
        modifier = Modifier.fillMaxWidth(),
        onClick = {
            val callback = runCatching { OAuthCallback() }.getOrNull()
            val (verifier, challenge) = if (spec.pkce) OAuth.pkce() else (null to null)
            val f = Flow(clientId, secret, SandCrypto.randomBytes(16).joinToString("") { "%02x".format(it) }, verifier, OAuth.REDIRECT_URI, callback)
            flow = f
            waiting = true
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(OAuth.authUrl(spec, clientId, f.redirect, f.state, challenge))))
            if (callback != null) scope.launch {
                val q = withContext(Dispatchers.IO) { callback.await(5 * 60 * 1000) }
                if (q != null) finish(q, f)
            }
        },
    ) { Text(if (kind == "gdrive") "Continue with Google" else "Continue with Dropbox") }

    if (waiting) {
        Text("Finish signing in in the browser. If it is left on an address that does not load, paste that address here:", color = Sand.textDim, modifier = Modifier.padding(top = 12.dp))
        OutlinedTextField(value = pasted, onValueChange = { pasted = it }, singleLine = true, label = { Text("Address the browser was left on") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = OAuthCallback.parse(pasted) != null, onClick = { flow?.let { finish(OAuthCallback.parse(pasted)!!, it) } }) { Text("Use this address") }
            TextButton(onClick = { waiting = false; flow?.callback?.close() }) { Text("Cancel") }
        }
    }
}

private class Flow(val clientId: String, val secret: String, val state: String, val verifier: String?, val redirect: String, val callback: OAuthCallback?)
