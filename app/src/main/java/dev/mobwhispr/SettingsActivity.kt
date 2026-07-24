package dev.mobwhispr

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

/**
 * Setup screen: the Groq API key, the microphone permission an IME cannot request
 * itself, and a shortcut to the system keyboard settings.
 *
 * The window is FLAG_SECURE so the key cannot be captured by screenshots or the
 * recents thumbnail, and the key is never written to the log.
 */
class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var apiKeyField: EditText
    private lateinit var apiKeyStatus: TextView
    private lateinit var permissionStatus: TextView
    private lateinit var permissionButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
        setContentView(R.layout.settings)
        prefs = Prefs(this)

        apiKeyField = findViewById(R.id.api_key_field)
        apiKeyStatus = findViewById(R.id.api_key_status)
        permissionStatus = findViewById(R.id.permission_status)
        permissionButton = findViewById(R.id.permission_button)

        // Only seed the field on a cold start: the view hierarchy restores itself
        // on rotation, and an unsaved edit must survive the permission dialog.
        if (savedInstanceState == null) apiKeyField.setText(prefs.apiKey)

        findViewById<Button>(R.id.api_key_save_button).setOnClickListener { saveApiKey() }
        permissionButton.setOnClickListener { requestMicrophonePermission() }
        findViewById<Button>(R.id.keyboard_settings_button).setOnClickListener {
            openKeyboardSettings()
        }
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_PERMISSION_REQUEST) renderStatus()
    }

    private fun saveApiKey() {
        prefs.apiKey = apiKeyField.text.toString()
        val saved = prefs.apiKey
        // Show the normalized value back so the field matches what is stored.
        apiKeyField.setText(saved)
        apiKeyField.setSelection(saved.length)
        renderStatus()
        Toast.makeText(
            this,
            if (saved.isEmpty()) R.string.api_key_cleared else R.string.api_key_saved,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun requestMicrophonePermission() {
        requestPermissions(
            arrayOf(Manifest.permission.RECORD_AUDIO),
            MICROPHONE_PERMISSION_REQUEST,
        )
    }

    private fun openKeyboardSettings() {
        try {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        } catch (error: ActivityNotFoundException) {
            Log.w(TAG, "Keyboard settings are unavailable", error)
            Toast.makeText(this, R.string.keyboard_settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderStatus() {
        apiKeyStatus.setText(
            if (prefs.hasApiKey) R.string.api_key_present else R.string.api_key_missing,
        )
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        permissionStatus.setText(
            if (granted) R.string.permission_granted else R.string.permission_denied,
        )
        permissionButton.isEnabled = !granted
    }

    private companion object {
        const val TAG = "MobWhispr"
        const val MICROPHONE_PERMISSION_REQUEST = 1
    }
}
