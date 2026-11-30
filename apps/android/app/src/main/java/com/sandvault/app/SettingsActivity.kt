package com.sandvault.app

import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.appbar.MaterialToolbar
import com.sandvault.app.core.AppMode
import com.sandvault.app.core.ModeChange
import com.sandvault.app.core.ModeSwitch
import com.sandvault.app.core.Origin
import kotlin.concurrent.thread

/**
 * The app's own settings — which mode, the server's address, the phone's
 * name. Everything about the vault itself is in the vault: the server's web
 * interface, or the phone app's own screens.
 *
 * Changes are saved as they are made; the main screen picks them up when it
 * comes back, switching mode or reconnecting as needed.
 */
class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setSupportActionBar(findViewById<MaterialToolbar>(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // Edge to edge (always, from Android 15): the toolbar's background
        // runs up under the status bar while its contents stay below it, and
        // the list keeps clear of the navigation bar and any cutout.
        val appBar = findViewById<View>(R.id.app_bar)
        val container = findViewById<View>(R.id.settings_container)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            appBar.setPadding(bars.left, bars.top, bars.right, 0)
            container.setPadding(bars.left, 0, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settings_container, SettingsFragment()).commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private lateinit var store: ConfigStore

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.sharedPreferencesName = ConfigStore.FILE
            setPreferencesFromResource(R.xml.preferences, rootKey)
            store = ConfigStore(requireContext())

            // The mode itself lives under KEY_MODE, as ConfigStore reads it;
            // the switch only shows it and writes it back, through ModeSwitch.
            val runOnPhone = findPreference<SwitchPreferenceCompat>(KEY_RUN_ON_PHONE)!!
            runOnPhone.isChecked = store.load().mode == AppMode.ON_PHONE
            runOnPhone.setOnPreferenceChangeListener { _, on ->
                val target = if (on == true) AppMode.ON_PHONE else AppMode.REMOTE
                when (val change = ModeSwitch.check(target, store.load())) {
                    is ModeChange.Apply -> {
                        store.save(change.config)
                        Shortcuts.update(requireContext())
                        showFor(target)
                        true
                    }
                    ModeChange.NeedsAddress -> {
                        // Nowhere to go yet: ask where; only a Continue there switches.
                        startActivity(SetupActivity.askForServer(requireContext()))
                        false
                    }
                    ModeChange.Same -> true
                }
            }

            findPreference<EditTextPreference>(ConfigStore.KEY_ADDRESS)!!.apply {
                setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
                setOnPreferenceChangeListener { pref, v ->
                    Origin.parse(v as String).fold(
                        onSuccess = { o ->
                            // Stored the way it will be read back: the origin, spelled out.
                            (pref as EditTextPreference).text = o.toString()
                            false
                        },
                        onFailure = { message(it.message ?: "That is not an address."); false },
                    )
                }
            }

            findPreference<Preference>("find_servers")!!.setOnPreferenceClickListener { discover(); true }

            findPreference<EditTextPreference>(ConfigStore.KEY_MACHINE)!!.apply {
                setOnBindEditTextListener { it.hint = store.defaultMachineName() }
                summaryProvider = Preference.SummaryProvider<EditTextPreference> {
                    getString(R.string.pref_machine_summary, store.machineName())
                }
                setOnPreferenceChangeListener { _, _ ->
                    // The vault on the phone opens under the new name from now on.
                    com.sandvault.app.phone.PhoneModel.get(requireContext()).lock()
                    com.sandvault.app.phone.PhoneVault.reset()
                    true
                }
            }
            findPreference<Preference>("version")!!.summary = BuildConfig.VERSION_NAME

            showFor(store.load().mode)
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            // The last rows scroll up clear of the navigation bar, rather than
            // the list stopping short of it with a dead band underneath.
            listView.clipToPadding = false
        }

        override fun onResume() {
            super.onResume()
            // Back from the address screen, which may have switched.
            val mode = store.load().mode
            findPreference<SwitchPreferenceCompat>(KEY_RUN_ON_PHONE)!!.isChecked = mode == AppMode.ON_PHONE
            showFor(mode)
        }

        private fun showFor(mode: AppMode?) {
            val phone = mode == AppMode.ON_PHONE
            findPreference<PreferenceCategory>("cat_remote")!!.isVisible = !phone
            findPreference<PreferenceCategory>("cat_phone")!!.isVisible = phone
        }

        private fun discover() {
            val ctx = requireContext()
            val waiting = AlertDialog.Builder(ctx).setMessage(R.string.setup_finding).show()
            thread(name = "sand-discovery") {
                val servers = LanDiscovery.find(ctx)
                activity?.runOnUiThread {
                    waiting.dismiss()
                    if (servers.isEmpty()) {
                        message(getString(R.string.setup_found_none))
                        return@runOnUiThread
                    }
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.pref_find)
                        .setItems(servers.map { "${it.name}\n${it.origin}" }.toTypedArray()) { _, i ->
                            findPreference<EditTextPreference>(ConfigStore.KEY_ADDRESS)!!.text = servers[i].origin.toString()
                        }
                        .show()
                }
            }
        }

        private fun message(text: String) {
            AlertDialog.Builder(requireContext()).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
        }

        private companion object {
            const val KEY_RUN_ON_PHONE = "run_on_phone"
        }
    }
}
