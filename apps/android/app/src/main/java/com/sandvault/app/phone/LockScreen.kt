package com.sandvault.app.phone

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sandvault.app.BuildConfig
import com.sandvault.app.R
import com.sandvault.app.core.vault.KitCode
import com.sandvault.app.core.vault.RecoveryKit

private enum class Door { UNLOCK, CREATE, KIT }

/**
 * The lock screen, with the web's doors: unlock the vault on this phone, or
 * — when there is none — create one, or bring one back from a recovery kit.
 */
@Composable
fun LockScreen(model: PhoneModel, onSwitch: () -> Unit, onAbout: () -> Unit) {
    var door by remember { mutableStateOf(if (model.vaultExists) Door.UNLOCK else Door.CREATE) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(24.dp))
        Image(painterResource(R.drawable.sand_logo), contentDescription = null, modifier = Modifier.size(64.dp))
        Text("SAND Vault", style = androidx.compose.material3.MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 10.dp))
        Text(
            "SECURE ARCHIVAL NETWORK DISTRIBUTION", fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = Sand.textMuted, letterSpacing = 2.sp, textAlign = TextAlign.Center,
        )
        Text("On this phone", color = Sand.accent, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(24.dp))

        model.unreadable?.let {
            Text(it, color = Sand.warn)
            Spacer(Modifier.height(16.dp))
        }

        when (door) {
            Door.UNLOCK -> UnlockDoor(model)
            Door.CREATE -> CreateDoor(model)
            Door.KIT -> KitDoor(model, replace = model.vaultExists)
        }

        Spacer(Modifier.height(16.dp))
        if (!model.vaultExists) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (door != Door.CREATE) TextButton(onClick = { door = Door.CREATE }) { Text("Create a new vault") }
                if (door != Door.KIT) TextButton(onClick = { door = Door.KIT }) { Text("I have a recovery kit") }
            }
        } else if (door == Door.KIT) {
            TextButton(onClick = { door = Door.UNLOCK }) { Text("Back to unlock") }
        }
        model.busy?.let {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(it, color = Sand.textDim, modifier = Modifier.padding(start = 10.dp))
            }
        }
        model.problem?.let { Text(it, color = Sand.error, modifier = Modifier.padding(top = 12.dp)) }
        model.message?.let { Text(it, color = Sand.textDim, modifier = Modifier.padding(top = 12.dp)) }

        Spacer(Modifier.height(32.dp))
        OutlinedButton(onClick = onSwitch) { Text(com.sandvault.app.core.ModeSwitch.label(com.sandvault.app.ConfigStore(LocalContext.current).load())) }
        TextButton(onClick = onAbout) { Text("About · Version ${BuildConfig.VERSION_NAME}", color = Sand.textMuted) }
    }
}

@Composable
private fun PasswordField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun UnlockDoor(model: PhoneModel) {
    var pw by remember { mutableStateOf("") }
    PasswordField("Vault password", pw) { pw = it; model.problem = null }
    Spacer(Modifier.height(12.dp))
    Button(onClick = { model.unlock(pw) }, enabled = pw.isNotEmpty() && model.busy == null && model.unreadable == null, modifier = Modifier.fillMaxWidth()) {
        Text("Unlock")
    }
}

@Composable
private fun CreateDoor(model: PhoneModel) {
    var pw by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    Text(
        "A new vault, on this phone. The password opens it; nothing can recover it. Connect three clouds next, so no one of them can read a file.",
        color = Sand.textDim,
    )
    Spacer(Modifier.height(12.dp))
    PasswordField("Choose a password", pw) { pw = it }
    Spacer(Modifier.height(8.dp))
    PasswordField("Type it again", again) { again = it }
    Spacer(Modifier.height(12.dp))
    Button(onClick = { model.create(pw) }, enabled = pw.length >= 8 && pw == again && model.busy == null, modifier = Modifier.fillMaxWidth()) {
        Text("Create the vault")
    }
    if (pw.isNotEmpty() && pw.length < 8) Text("At least 8 characters.", color = Sand.textMuted, fontSize = 12.sp)
}

@Composable
private fun KitDoor(model: PhoneModel, replace: Boolean) {
    var kit by remember { mutableStateOf<ByteArray?>(null) }
    var kitName by remember { mutableStateOf("") }
    var secretKind by remember { mutableStateOf(RecoveryKit.SECRET_CODE) }
    var secret by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    var confirmReplace by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            secretKind = RecoveryKit.inspect(RecoveryKit.readZip(bytes)).secret
            kit = bytes
            kitName = uri.lastPathSegment?.substringAfterLast('/') ?: "kit"
            model.problem = null
        }.onFailure { model.problem = it.message }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Recovery kit", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text("Every cloud comes back connected, and the newest index on them is used.", color = Sand.textDim)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { pick.launch(arrayOf("application/zip", "application/octet-stream", "application/json", "*/*")) }) {
                Text(if (kit == null) "Choose the kit (.zip)" else kitName)
            }
            if (kit != null) {
                Spacer(Modifier.height(8.dp))
                if (secretKind == RecoveryKit.SECRET_CODE) {
                    OutlinedTextField(
                        value = secret, onValueChange = { secret = it.uppercase() }, singleLine = true,
                        label = { Text("Recovery code") }, textStyle = Mono, modifier = Modifier.fillMaxWidth(),
                        supportingText = {
                            val clean = secret.filter { it.isLetterOrDigit() }
                            when {
                                clean.length < KitCode.SYMBOLS -> Text("${clean.length} of 25")
                                !KitCode.looksValid(secret) -> Text("That code has a typo in it.", color = Sand.error)
                                else -> Text("Looks right.", color = Sand.success)
                            }
                        },
                    )
                } else {
                    PasswordField("The vault password the kit was made with", secret) { secret = it }
                }
                PasswordField("A password for the vault on this phone", pw) { pw = it }
                if (replace) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = confirmReplace, onCheckedChange = { confirmReplace = it })
                        Text("Replace the vault already on this phone (its file is set aside, not deleted)", color = Sand.warn)
                    }
                }
                Spacer(Modifier.height(8.dp))
                val ready = (secretKind != RecoveryKit.SECRET_CODE || KitCode.looksValid(secret)) && secret.isNotEmpty() &&
                    pw.length >= 8 && (!replace || confirmReplace) && model.busy == null
                Button(onClick = { model.importKit(kit!!, secret, pw, replace) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text("Recover the vault")
                }
            }
        }
    }
}
