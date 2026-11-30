package com.sandvault.app.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.sandvault.app.ConfigStore
import com.sandvault.app.MainActivity
import com.sandvault.app.SetupActivity
import com.sandvault.app.Shortcuts
import com.sandvault.app.core.AppMode
import com.sandvault.app.core.ModeChange
import com.sandvault.app.core.ModeSwitch

/**
 * "Run on this phone": SAND Vault as a native app. No server and no web
 * view — the vault file, the keys and the pipeline are the app's own code
 * (:core's vault package), and these screens are Compose.
 */
class PhoneActivity : ComponentActivity() {
    private var stoppedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Shortcuts.update(this)
        val model = PhoneModel.get(this)
        setContent {
            SandTheme {
                PhoneApp(model, onSwitch = { switchToServer() })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Locked after a while out of sight, as the server locks an idle vault.
        val model = PhoneModel.get(this)
        if (stoppedAt != 0L && SystemClock.elapsedRealtime() - stoppedAt > IDLE_LOCK_MS && model.unlocked && model.transfers.isEmpty()) {
            model.lock()
        }
        stoppedAt = 0L
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
    }

    /** One tap to the server: straight there if an address is set, else the address screen first. */
    private fun switchToServer() {
        val store = ConfigStore(this)
        when (val change = ModeSwitch.check(AppMode.REMOTE, store.load())) {
            is ModeChange.Apply -> {
                store.save(change.config)
                Shortcuts.update(this)
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            }
            ModeChange.NeedsAddress -> startActivity(SetupActivity.askForServer(this))
            ModeChange.Same -> Unit
        }
    }

    companion object {
        const val IDLE_LOCK_MS = 30 * 60 * 1000L

        fun open(context: Context) = Intent(context, PhoneActivity::class.java)
    }
}

@Composable
fun PhoneApp(model: PhoneModel, onSwitch: () -> Unit) {
    val nav = rememberNavController()
    LaunchedEffect(Unit) { model.inspect() }
    NavHost(navController = nav, startDestination = "vault") {
        composable("vault") {
            if (!model.unlocked) {
                LockScreen(model, onSwitch = onSwitch, onAbout = { nav.navigate("about") })
            } else {
                BrowseScreen(
                    model,
                    onAccounts = { nav.navigate("accounts") },
                    onAbout = { nav.navigate("about") },
                    onSwitch = onSwitch,
                )
            }
        }
        composable("accounts") { AccountsScreen(model, onBack = { nav.popBackStack() }, onAdd = { nav.navigate("add") }) }
        composable("add") { AddAccountScreen(model, onDone = { nav.popBackStack() }) }
        composable("about") { AboutScreen(onBack = { nav.popBackStack() }) }
    }
}
