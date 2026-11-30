package com.sandvault.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sandvault.app.core.AppMode
import com.sandvault.app.core.DiscoveryProtocol
import com.sandvault.app.core.Origin
import com.sandvault.app.phone.PhoneActivity
import kotlin.concurrent.thread

/**
 * The first screen: is the vault on another machine, or on this phone?
 *
 * Only the choice is made here. What happens to the vault — a new one, or
 * one restored from a recovery kit — is the vault's own lock screen, which
 * comes next: the server's web page, or the phone app's own (PhoneActivity).
 *
 * Opened by a mode switch that has no server address yet ([askForServer]),
 * it is the address screen: Continue switches, Back leaves everything as it was.
 */
class SetupActivity : AppCompatActivity() {
    private var mode: AppMode? = null

    private lateinit var remote: MaterialCardView
    private lateinit var phone: MaterialCardView
    private lateinit var remoteFields: View
    private lateinit var addressLayout: TextInputLayout
    private lateinit var address: TextInputEditText
    private lateinit var found: LinearLayout
    private lateinit var find: MaterialButton
    private lateinit var go: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        remote = findViewById(R.id.card_remote)
        phone = findViewById(R.id.card_phone)
        remoteFields = findViewById(R.id.remote_fields)
        addressLayout = findViewById(R.id.address_layout)
        address = findViewById(R.id.address)
        found = findViewById(R.id.found)
        find = findViewById(R.id.find)
        go = findViewById(R.id.go)
        findViewById<android.widget.TextView>(R.id.version).text =
            getString(R.string.setup_version, BuildConfig.VERSION_NAME)

        val store = ConfigStore(this)
        val existing = store.load()
        address.setText(existing.serverAddress)

        val forServer = intent.getBooleanExtra(EXTRA_FOR_SERVER, false)

        remote.setOnClickListener { choose(AppMode.REMOTE) }
        phone.setOnClickListener { choose(AppMode.ON_PHONE) }
        address.doAfterTextChanged { addressLayout.error = null; refresh() }
        find.setOnClickListener { discover() }
        go.setOnClickListener {
            val m = mode ?: return@setOnClickListener
            var c = store.load().copy(mode = m)
            if (m == AppMode.REMOTE) {
                val o = Origin.parse(address.text.toString()).getOrElse {
                    addressLayout.error = it.message
                    return@setOnClickListener
                }
                c = c.copy(serverAddress = o.toString())
            }
            store.save(c)
            Shortcuts.update(this)
            val next = if (m == AppMode.ON_PHONE) PhoneActivity.open(this) else Intent(this, MainActivity::class.java)
            startActivity(next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        }
        choose(if (forServer) AppMode.REMOTE else existing.mode)
    }

    companion object {
        private const val EXTRA_FOR_SERVER = "for_server"

        /** The address screen a switch to the server opens when no address is set yet. */
        fun askForServer(context: Context): Intent =
            Intent(context, SetupActivity::class.java).putExtra(EXTRA_FOR_SERVER, true)
    }

    private fun choose(m: AppMode?) {
        mode = m
        remote.isChecked = m == AppMode.REMOTE
        phone.isChecked = m == AppMode.ON_PHONE
        remoteFields.visibility = if (m == AppMode.REMOTE) View.VISIBLE else View.GONE
        refresh()
    }

    private fun refresh() {
        go.isEnabled = when (mode) {
            AppMode.REMOTE -> !address.text.isNullOrBlank()
            AppMode.ON_PHONE -> true
            null -> false
        }
    }

    private fun discover() {
        find.isEnabled = false
        find.setText(R.string.setup_finding)
        found.removeAllViews()
        thread(name = "sand-discovery") {
            val servers = LanDiscovery.find(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                find.isEnabled = true
                find.setText(R.string.setup_find)
                showFound(servers)
            }
        }
    }

    private fun showFound(servers: List<DiscoveryProtocol.Found>) {
        found.removeAllViews()
        if (servers.isEmpty()) {
            found.addView(android.widget.TextView(this).apply {
                setText(R.string.setup_found_none)
                setTextColor(getColor(R.color.sand_muted))
            })
            return
        }
        for (s in servers) {
            found.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.setup_found_item, s.name, s.origin.toString())
                isAllCaps = false
                setOnClickListener { address.setText(s.origin.toString()) }
            })
        }
    }
}
