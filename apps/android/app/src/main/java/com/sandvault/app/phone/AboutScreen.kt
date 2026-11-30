package com.sandvault.app.phone

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sandvault.app.BuildConfig
import com.sandvault.app.ConfigStore
import com.sandvault.app.R
import com.sandvault.app.core.vault.PhoneScope

/** What the phone app is, what it does, and — honestly — what it does not do yet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    Scaffold(
        containerColor = Sand.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Sand.bg),
                title = { Text("About", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            Row {
                Image(painterResource(R.drawable.sand_logo), contentDescription = null, modifier = Modifier.size(40.dp))
                Column(Modifier.padding(start = 12.dp)) {
                    Text("SAND Vault", style = MaterialTheme.typography.titleMedium)
                    Text("Version ${BuildConfig.VERSION_NAME}", color = Sand.textDim, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "On this phone, SAND Vault is a native app: the vault file, its keys and the whole pipeline — " +
                    "compress, cut into k-of-n shards, seal each with AES-256-GCM, spread across your clouds — " +
                    "run here, in the same format the SAND server writes. A vault made here opens on a server, " +
                    "and a server's recovery kit opens here.",
                color = Sand.textDim,
            )
            Spacer(Modifier.height(8.dp))
            Text("This phone writes the vault's index as \"${ConfigStore(context).machineName()}\".", color = Sand.textMuted, fontSize = 12.sp)
            Spacer(Modifier.height(20.dp))
            Text("Not in the phone app yet", style = MaterialTheme.typography.titleMedium, color = Sand.accent)
            Text("Everything here still works on a SAND server; connect to one from the menu.", color = Sand.textMuted, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            for (item in PhoneScope.NOT_YET) {
                Text("· $item", color = Sand.textDim, modifier = Modifier.padding(vertical = 3.dp))
            }
        }
    }
}
