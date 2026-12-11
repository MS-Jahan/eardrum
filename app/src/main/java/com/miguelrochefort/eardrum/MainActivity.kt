package com.miguelrochefort.eardrum

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.preference.PreferenceManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * Settings screen and the only place the recorder is started from while the app
 * is visible. Starting a `microphone` foreground service from here is what makes
 * Android 14+ accept it: the app is in use, so the while-in-use RECORD_AUDIO
 * permission is in effect.
 */
class MainActivity : ComponentActivity() {

    private var sharedPreferences: SharedPreferences? = null
    private var enableRecording: Boolean = true

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (requiredRuntimePermissions().all { granted(it) }) startRecorderService()
        }

    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == Constants.PREF_ENABLE_RECORDING) {
                enableRecording = prefs.getBoolean(Constants.PREF_ENABLE_RECORDING, true)
                if (enableRecording) {
                    if (requiredRuntimePermissions().all { granted(it) }) startRecorderService()
                    else requestPermissions.launch(requiredRuntimePermissions().toTypedArray())
                } else {
                    stopRecorderService()
                }
            }
            // Segment length, retention, format and endpoint are read by the service
            // itself: length on the next segment, retention immediately. Poke it so a
            // shortened retention window is applied now instead of at the next segment.
            // Turning mobile uploads on releases the queued work straight away.
            if (key == Constants.PREF_UPLOAD_ON_MOBILE) UploadQueue.drain(this)
            if (key == Constants.PREF_SEGMENT_MINUTES ||
                key == Constants.PREF_RETENTION_DAYS
            ) {
                if (enableRecording) startRecorderService()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        enableRecording = sharedPreferences?.getBoolean(Constants.PREF_ENABLE_RECORDING, true) ?: true
        UploadQueue.install(this)
        setContent { UI().Scaffold_Main() }
    }

    override fun onStart() {
        super.onStart()
        // Uploads waiting for a network are retried whenever the user opens the app.
        UploadQueue.drain(this)
        if (!enableRecording) return

        // The alarm/boot path cannot legally start a microphone foreground service,
        // so a pending resume is honoured here, with a visible activity.
        sharedPreferences?.edit()?.putBoolean(Constants.PREF_RESUME_PENDING, false)?.apply()

        val missing = requiredRuntimePermissions().filterNot { granted(it) }
        if (missing.isEmpty()) startRecorderService() else requestPermissions.launch(missing.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        sharedPreferences?.registerOnSharedPreferenceChangeListener(listener)
    }

    override fun onPause() {
        super.onPause()
        sharedPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun requiredRuntimePermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun startRecorderService() {
        val intent = Intent(this, AudioRecorderService::class.java)
            .setAction(Constants.ACTION_START_SEGMENT)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopRecorderService() {
        stopService(Intent(this, AudioRecorderService::class.java))
    }
}
