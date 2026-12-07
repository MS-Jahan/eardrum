package com.miguelrochefort.eardrum

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults.topAppBarColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import me.zhanghai.compose.preference.ListPreferenceType
import me.zhanghai.compose.preference.ProvidePreferenceLocals
import me.zhanghai.compose.preference.listPreference
import me.zhanghai.compose.preference.preference
import me.zhanghai.compose.preference.sliderPreference
import me.zhanghai.compose.preference.switchPreference
import me.zhanghai.compose.preference.textFieldPreference

class UI {

    @OptIn(ExperimentalMaterial3Api::class)
    @Preview
    @Composable
    fun Scaffold_Main() {
        Scaffold(
            topBar = {
                TopAppBar(
                    colors = topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        titleContentColor = MaterialTheme.colorScheme.primary,
                    ),
                    title = { Text("Eardrum") }
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier.padding(innerPadding),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                SettingsPage()
            }
        }
    }

    /**
     * Settings are stored in the default SharedPreferences and re-read by
     * [AudioRecorderService] on every segment, so changes need no restart.
     * https://github.com/zhanghai/ComposePreference
     */
    @Composable
    fun SettingsPage() {
        val context = LocalContext.current
        // Recomputed on every recomposition after returning from a settings screen.
        var dkma by remember { mutableStateOf(DkmaHelper.state(context)) }

        ProvidePreferenceLocals {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                switchPreference(
                    key = Constants.PREF_ENABLE_RECORDING,
                    defaultValue = true,
                    title = { Text(text = "Enable recording") },
                    summary = { Text(text = if (it) "On" else "Off") }
                )
                sliderPreference(
                    key = "recording_length",
                    defaultValue = Constants.RECORDING_LENGTH,
                    title = { Text(text = "Segment length") },
                    valueRange = 0.5f..5f,
                    valueSteps = 8,
                    summary = { Text(text = "Minutes") },
                    valueText = { Text(text = "%.1f".format(it)) }
                )
                listPreference(
                    key = "media_format",
                    defaultValue = Constants.MEDIA_FORMAT,
                    values = listOf("opus", "mp4", "3gpp"),
                    title = { Text(text = "Media format") },
                    summary = { Text(text = it) },
                    type = ListPreferenceType.DROPDOWN_MENU
                )
                textFieldPreference(
                    key = "api_endpoint",
                    defaultValue = Constants.API_URL,
                    title = { Text(text = "Upload endpoint") },
                    textToValue = { it },
                    summary = { Text(text = it.ifBlank { "Disabled — recordings stay on device" }) }
                )
                // The whole dontkillmyapp.com problem in one row.
                preference(
                    key = "battery_reliability",
                    title = { Text(text = context.getString(R.string.battery_title)) },
                    summary = {
                        val text = context.getString(R.string.manufacturer_note, dkma.manufacturer) + " " +
                            context.getString(
                                if (dkma.batteryOptimizationIgnored) R.string.battery_summary_ok
                                else R.string.battery_summary_bad
                            )
                        Text(text = text)
                    },
                    onClick = {
                        dkma = DkmaHelper.state(context)
                        if (!dkma.batteryOptimizationIgnored) {
                            DkmaHelper.requestIgnoreBatteryOptimizations(context)
                        } else {
                            DkmaHelper.openAutostartSettings(context)
                        }
                    }
                )
            }
        }
    }
}
