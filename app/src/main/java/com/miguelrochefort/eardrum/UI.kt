package com.miguelrochefort.eardrum

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults.topAppBarColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import me.zhanghai.compose.preference.ListPreferenceType
import me.zhanghai.compose.preference.ProvidePreferenceLocals
import me.zhanghai.compose.preference.listPreference
import me.zhanghai.compose.preference.preference
import me.zhanghai.compose.preference.switchPreference
import me.zhanghai.compose.preference.textFieldPreference
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Which page is showing. Two screens do not need a navigation library. */
private enum class Screen { SETTINGS, JOBS }

class UI {

    @OptIn(ExperimentalMaterial3Api::class)
    @Preview
    @Composable
    fun Scaffold_Main() {
        val context = LocalContext.current
        var screen by remember { mutableStateOf(Screen.SETTINGS) }

        // Pick up jobs left over from a previous run of the app.
        LaunchedEffect(Unit) { UploadQueue.refresh(context) }

        Scaffold(
            topBar = {
                TopAppBar(
                    colors = topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        titleContentColor = MaterialTheme.colorScheme.primary,
                    ),
                    navigationIcon = {
                        if (screen != Screen.SETTINGS) {
                            IconButton(onClick = { screen = Screen.SETTINGS }) {
                                Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                    },
                    title = { Text(if (screen == Screen.SETTINGS) "Eardrum" else "Upload jobs") }
                )
            },
        ) { innerPadding ->
            Column(modifier = Modifier.padding(innerPadding)) {
                when (screen) {
                    Screen.SETTINGS -> SettingsPage(onOpenJobs = { screen = Screen.JOBS })
                    Screen.JOBS -> JobsPage()
                }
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
    fun SettingsPage(onOpenJobs: () -> Unit) {
        val context = LocalContext.current
        // Recomputed on every recomposition after returning from a settings screen.
        var dkma by remember { mutableStateOf(DkmaHelper.state(context)) }
        val jobs by UploadQueue.jobs.collectAsState()
        val active = jobs.count { it.state == UploadState.RUNNING || it.state == UploadState.PENDING }
        val failed = jobs.count { it.state == UploadState.FAILED }

        ProvidePreferenceLocals {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                switchPreference(
                    key = Constants.PREF_ENABLE_RECORDING,
                    defaultValue = true,
                    title = { Text(text = "Enable recording") },
                    summary = { Text(text = if (it) "On" else "Off") }
                )
                switchPreference(
                    key = Constants.PREF_UPLOAD_ON_MOBILE,
                    defaultValue = false,
                    title = { Text(text = "Upload on mobile data") },
                    summary = {
                        Text(
                            text = if (it) "On: uploads also use mobile data"
                            else "Off: uploads wait for Wi-Fi"
                        )
                    }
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
                    key = Constants.PREF_AUDIO_CHANNELS,
                    defaultValue = Constants.DEFAULT_AUDIO_CHANNELS,
                    values = Constants.AUDIO_CHANNEL_CHOICES,
                    title = { Text(text = "Channels") },
                    summary = { Text(text = Constants.channelsLabel(it)) },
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
                    key = Constants.PREF_TELEGRAM_TOKEN,
                    defaultValue = "",
                    title = { Text(text = "Telegram bot token") },
                    textToValue = { it.trim() },
                    summary = { Text(text = mask(it)) }
                )
                textFieldPreference(
                    key = Constants.PREF_TELEGRAM_CHAT_ID,
                    defaultValue = "",
                    title = { Text(text = "Telegram chat id") },
                    textToValue = { it.trim() },
                    summary = {
                        Text(text = it.ifBlank { "Not set — recordings stay on device" })
                    }
                )
                textFieldPreference(
                    key = Constants.PREF_TELEGRAM_API_BASE,
                    defaultValue = Constants.DEFAULT_TELEGRAM_API_BASE,
                    title = { Text(text = "Telegram API base URL") },
                    textToValue = { it.trim() },
                    summary = {
                        Text(
                            text = if (it.isBlank() || it == Constants.DEFAULT_TELEGRAM_API_BASE)
                                "api.telegram.org (50 MB limit)"
                            else "$it (self-hosted: up to 2000 MB)"
                        )
                    }
                )
                // Background survival is three separate steps, each opening its own screen.
                preference(
                    key = "battery_unrestricted",
                    title = { Text(text = "Battery: allow background use") },
                    summary = {
                        Text(
                            text = if (dkma.batteryOptimizationIgnored)
                                "Exempt from battery optimization (on)"
                            else "Not exempt. Tap, then choose Allow / Don't optimize"
                        )
                    },
                    onClick = {
                        DkmaHelper.requestIgnoreBatteryOptimizations(context)
                        dkma = DkmaHelper.state(context)
                    }
                )
                preference(
                    key = "vendor_autostart",
                    title = { Text(text = "Autostart / protected apps") },
                    summary = {
                        Text(
                            text = (dkma.vendor?.let { "${dkma.manufacturer}: " } ?: "") +
                                "Tap to open the screen, then turn Eardrum on " +
                                "(Autostart, Protected apps, or Never sleeping)."
                        )
                    },
                    onClick = { DkmaHelper.openAutostartSettings(context) }
                )
                preference(
                    key = "device_guide",
                    title = { Text(text = "Device guide") },
                    summary = { Text(text = "Step-by-step for ${dkma.manufacturer} (dontkillmyapp.com)") },
                    onClick = { DkmaHelper.openDkma(context) }
                )
                preference(
                    key = "upload_jobs",
                    title = { Text(text = "Upload jobs") },
                    summary = {
                        Text(
                            text = when {
                                jobs.isEmpty() -> "Nothing uploaded yet"
                                else -> "$active in progress, $failed failed, ${jobs.size} total"
                            }
                        )
                    },
                    onClick = onOpenJobs
                )
            }
        }
    }

    /** Upload history: what is running, what worked, what failed, and why. */
    @Composable
    fun JobsPage() {
        val context = LocalContext.current
        val jobs by UploadQueue.jobs.collectAsState()
        // Newest activity first, so the latest upload is at the top.
        val newestFirst by remember { derivedStateOf { jobs.sortedByDescending { it.updatedAt } } }
        // Only the first page is composed; the next page loads as the user nears the end.
        var shown by remember { mutableIntStateOf(JOBS_PAGE_SIZE) }
        val listState = rememberLazyListState()

        LaunchedEffect(listState) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
                .distinctUntilChanged()
                .collect { lastVisible ->
                    if (lastVisible >= shown - JOBS_PREFETCH && shown < newestFirst.size) {
                        shown = minOf(shown + JOBS_PAGE_SIZE, newestFirst.size)
                    }
                }
        }

        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            if (jobs.isEmpty()) {
                item {
                    Text(
                        text = "No upload jobs yet.",
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
            items(newestFirst.take(shown), key = { it.id }) { job ->
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        text = job.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${job.state} · ${formatSize(job.sizeBytes)} · tries ${job.attempts}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = job.message.ifBlank { "—" },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (job.state == UploadState.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = formatTime(job.updatedAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Retrying needs the recording still on disk.
                        if (job.state != UploadState.RUNNING &&
                            File(context.getExternalFilesDir(null), job.id).exists()
                        ) {
                            TextButton(onClick = { UploadQueue.retry(context, job.id) }) {
                                Text("Retry")
                            }
                        }
                        TextButton(onClick = { UploadQueue.forget(context, job.id) }) {
                            Text("Dismiss")
                        }
                    }
                }
            }
            if (newestFirst.size > shown) {
                item {
                    Text(
                        text = "Loading earlier uploads… (${shown} of ${newestFirst.size})",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

/** Upload jobs shown per page, and how close to the end the next page is requested. */
private const val JOBS_PAGE_SIZE = 30
private const val JOBS_PREFETCH = 5

/** Never show a bot token in the clear. */
private fun mask(token: String): String = when {
    token.isBlank() -> "Not set — uploads disabled"
    token.length <= 8 -> "••••"
    else -> token.take(4) + "…" + token.takeLast(4)
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

private fun formatTime(epochMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))
