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
     * Settings live in the default SharedPreferences. The service re-reads them on
     * every command and on every segment, so segment length applies from the next
     * segment and retention applies immediately — no app restart.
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
                listPreference(
                    key = Constants.PREF_SEGMENT_MINUTES,
                    defaultValue = Constants.DEFAULT_SEGMENT_MINUTES,
                    values = Constants.SEGMENT_MINUTES_CHOICES,
                    title = { Text(text = "Segment length") },
                    summary = { Text(text = Constants.segmentLabel(it)) },
                    type = ListPreferenceType.DROPDOWN_MENU
                )
                listPreference(
                    key = Constants.PREF_MEDIA_FORMAT,
                    defaultValue = Constants.MEDIA_FORMAT,
                    values = listOf("opus", "mp4", "3gpp"),
                    title = { Text(text = "Media format") },
                    summary = { Text(text = it) },
                    type = ListPreferenceType.DROPDOWN_MENU
                )
                listPreference(
                    key = Constants.PREF_RETENTION_DAYS,
                    defaultValue = Constants.DEFAULT_RETENTION_DAYS,
                    values = Constants.RETENTION_DAYS_CHOICES,
                    title = { Text(text = "Delete recordings after") },
                    summary = { Text(text = Constants.retentionLabel(it)) },
                    type = ListPreferenceType.DROPDOWN_MENU
                )
                textFieldPreference(
                    key = Constants.PREF_API_ENDPOINT,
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
