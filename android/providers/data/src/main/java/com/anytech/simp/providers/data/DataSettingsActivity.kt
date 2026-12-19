package com.anytech.simp.providers.data

import android.Manifest
import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.android.material.button.MaterialButton

/** Explicit local consent & tiered permissions screen for `:providers:data` (`data` scope). */
class DataSettingsActivity : AppCompatActivity() {
    companion object {
        private const val REQ_CONTACTS = 5101
        private const val REQ_LEGACY_STORAGE = 5102
    }

    private lateinit var engine: DataEngine
    private lateinit var privilegedRuntime: PrivilegedRuntime
    private lateinit var contactsStep: View
    private lateinit var storageStep: View
    private lateinit var privStep: View
    private var contactsAppInfoButton: MaterialButton? = null
    private var storageAppInfoButton: MaterialButton? = null

    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 2_000L)
        }
    }
    private val privListener = Runnable { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.activity_data_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = getString(R.string.simp_data_title)
            setDisplayHomeAsUpEnabled(true)
        }
        engine = DataEngine.get(this)
        privilegedRuntime = PrivilegedRuntime.get(this)

        findViewById<Switch>(R.id.dataSwitch).apply {
            isChecked = DataSetup.userEnabled(this@DataSettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                DataSetup.setUserEnabled(this@DataSettingsActivity, checked)
                GatewayRuntime.get(this@DataSettingsActivity).connect()
                render()
            }
        }

        val list = findViewById<LinearLayout>(R.id.dataSteps)
        contactsStep = SetupStep.add(list)
        storageStep = SetupStep.add(list)
        privStep = SetupStep.add(list)

        contactsAppInfoButton = outlinedButton(getString(R.string.simp_data_action_app_info)).apply {
            setOnClickListener { attempt { startActivity(DataSetup.openAppInfoIntent(this@DataSettingsActivity)) } }
        }
        SetupStep.actions(contactsStep).addView(contactsAppInfoButton)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            storageAppInfoButton = outlinedButton(getString(R.string.simp_data_action_app_info)).apply {
                setOnClickListener { attempt { startActivity(DataSetup.openAppInfoIntent(this@DataSettingsActivity)) } }
            }
            SetupStep.actions(storageStep).addView(storageAppInfoButton)
        }

        findViewById<MaterialButton>(R.id.dataPrivilegedManageButton).setOnClickListener {
            attempt { startActivity(DataSetup.openPrivilegedSetupIntent(this)) }
        }
    }

    override fun onResume() {
        super.onResume()
        privilegedRuntime.addListener(privListener)
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        privilegedRuntime.removeListener(privListener)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        GatewayRuntime.get(this).connect()
        render()
    }

    private fun outlinedButton(label: String): MaterialButton = MaterialButton(
        this,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        text = label
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
    }

    private fun requestContactsPermissions() {
        val prefs = DataSetup.prefsOrNull(this)
        val promptedBefore = prefs?.getBoolean(DataSetup.KEY_CONTACTS_PROMPTED, false) ?: false
        val showRationale =
            ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.READ_CONTACTS) ||
                ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_CONTACTS)

        if (promptedBefore && !showRationale && !DataSetup.isContactsGranted(this)) {
            attempt { startActivity(DataSetup.openAppInfoIntent(this)) }
            return
        }
        prefs?.edit()?.putBoolean(DataSetup.KEY_CONTACTS_PROMPTED, true)?.apply()
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS),
            REQ_CONTACTS,
        )
    }

    private fun requestStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(DataSetup.openManageAllFilesIntent(this))
            } catch (_: Exception) {
                attempt { startActivity(DataSetup.openFallbackManageAllFilesIntent()) }
            }
            return
        }

        val prefs = DataSetup.prefsOrNull(this)
        val promptedBefore = prefs?.getBoolean(DataSetup.KEY_STORAGE_PROMPTED, false) ?: false
        val showRationale =
            ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.READ_EXTERNAL_STORAGE) ||
                ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)

        if (promptedBefore && !showRationale && !DataSetup.isAllFilesStorageGranted(this)) {
            attempt { startActivity(DataSetup.openAppInfoIntent(this)) }
            return
        }
        prefs?.edit()?.putBoolean(DataSetup.KEY_STORAGE_PROMPTED, true)?.apply()
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            REQ_LEGACY_STORAGE,
        )
    }

    @SuppressLint("SetTextI18n")
    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.dataSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val contactsGranted = DataSetup.isContactsGranted(this)
        val allFilesGranted = DataSetup.isAllFilesStorageGranted(this)
        val privReady = DataSetup.isPrivilegedReady(this)
        val prefs = DataSetup.prefsOrNull(this)

        // Step 1: Contacts runtime permissions (READ_CONTACTS + WRITE_CONTACTS)
        val contactsPrompted = prefs?.getBoolean(DataSetup.KEY_CONTACTS_PROMPTED, false) ?: false
        val contactsPermanentlyDenied = !contactsGranted && contactsPrompted &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.READ_CONTACTS) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_CONTACTS)

        SetupStep.bind(
            contactsStep,
            1,
            getString(R.string.simp_data_step_contacts_title),
            if (contactsGranted) null else getString(R.string.simp_data_step_contacts_caption),
            if (contactsGranted) SetupStep.State.DONE else SetupStep.State.CURRENT,
            if (contactsPermanentlyDenied) {
                getString(R.string.simp_data_action_app_info)
            } else {
                getString(R.string.simp_data_action_grant_contacts)
            },
        ) {
            requestContactsPermissions()
        }
        contactsAppInfoButton?.visibility =
            if (!contactsGranted && contactsPrompted && !contactsPermanentlyDenied) View.VISIBLE else View.GONE

        // Step 2: Shared storage access (MANAGE_EXTERNAL_STORAGE on API 30+, READ/WRITE on API 24-29)
        val storageCaption = when {
            allFilesGranted -> null
            privReady -> getString(R.string.simp_data_step_storage_priv_caption)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> getString(R.string.simp_data_step_storage_r_caption)
            else -> getString(R.string.simp_data_step_storage_legacy_caption)
        }
        val storageAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getString(R.string.simp_data_action_open_storage)
        } else {
            getString(R.string.simp_data_action_grant_storage)
        }
        SetupStep.bind(
            storageStep,
            2,
            getString(R.string.simp_data_step_storage_title),
            storageCaption,
            if (allFilesGranted) SetupStep.State.DONE else SetupStep.State.CURRENT,
            storageAction,
        ) {
            requestStoragePermissions()
        }
        val storagePrompted = prefs?.getBoolean(DataSetup.KEY_STORAGE_PROMPTED, false) ?: false
        storageAppInfoButton?.visibility =
            if (!allFilesGranted && storagePrompted && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                View.VISIBLE
            } else {
                View.GONE
            }

        // Step 3: Privileged broker (uid 2000)
        val supportedR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val paired = privilegedRuntime.isPaired()
        val privCaption = when {
            privReady -> null
            !supportedR -> getString(R.string.simp_data_step_priv_below_r_caption)
            paired -> getString(R.string.simp_data_step_priv_paired_caption)
            else -> getString(R.string.simp_data_step_priv_unpaired_caption)
        }
        val privAction = if (supportedR && paired) {
            getString(R.string.simp_data_action_start_priv)
        } else {
            getString(R.string.simp_data_action_setup_priv)
        }
        SetupStep.bind(
            privStep,
            3,
            getString(R.string.simp_data_step_priv_title),
            privCaption,
            if (privReady) SetupStep.State.DONE else SetupStep.State.CURRENT,
            privAction,
        ) {
            attempt { startActivity(DataSetup.openPrivilegedSetupIntent(this)) }
        }

        val health = engine.health()
        val status = health.get("status").asString
        val apiLevel = health.get("apiLevel").asInt
        val storageTier = health.get("storageAccess").asString
        val serverGranted = engine.hasServerGrant()

        findViewById<TextView>(R.id.dataStatusText).text = when {
            status == "disabled" -> "Data & app access is off"
            !serverGranted -> "Waiting for server data grant"
            status == "ready" -> "Ready"
            else -> "Ready for enabled tiers"
        }

        val contactsLabel = if (contactsGranted) "Contacts ready" else "Contacts off"
        val storageLabel = when (storageTier) {
            "privileged" -> "Shell storage"
            "all_files" -> "All files"
            "scoped" -> "Scoped storage"
            else -> "No shared storage"
        }
        val privLabel = if (privReady) "Privileged uid 2000 active" else "Standard tier"
        findViewById<TextView>(R.id.dataCapabilitiesText).text =
            "API $apiLevel \u00B7 $contactsLabel \u00B7 $storageLabel \u00B7 $privLabel"

        findViewById<View>(R.id.dataPrivilegedManageButton).visibility =
            if (privReady) View.VISIBLE else View.GONE
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }
}
