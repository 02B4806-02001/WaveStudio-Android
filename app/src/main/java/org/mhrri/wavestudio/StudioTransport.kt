package org.mhrri.wavestudio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

internal enum class StudioPage(val title: Int, val icon: ImageVector) {
    Scope(R.string.studio_scope_options, Icons.Default.Tune),
    Devices(R.string.studio_devices, Icons.Default.SpeakerGroup),
    Takes(R.string.studio_takes, Icons.Default.Mic),
    Profiles(R.string.studio_profiles, Icons.Default.LibraryMusic),
    Response(R.string.studio_response, Icons.AutoMirrored.Filled.ShowChart),
}

@Stable
internal class StudioUi(private val prefs: android.content.SharedPreferences) {
    var page by mutableStateOf<StudioPage?>(null)
    var history by mutableStateOf(false)
    var recordingPanel by mutableStateOf(false)
    var interval by mutableStateOf(prefs.getBoolean("interval", false))
        private set
    var compare by mutableStateOf(prefs.getBoolean("showCompare", false))
        private set

    fun useIntervals(value: Boolean) {
        interval = value
        prefs.edit().putBoolean("interval", value).apply()
    }

    fun showComparison(value: Boolean) {
        compare = value
        prefs.edit().putBoolean("showCompare", value).apply()
    }
}

@Composable
internal fun StudioMenu(vm: AudioEngineViewModel, ui: StudioUi) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.size(38.dp)) {
            Icon(Icons.Default.MoreHoriz, stringResource(R.string.studio_tools),
                Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onSurface)
        }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(16.dp),
            containerColor = studioGroup) {
            @Composable fun item(id: Int, symbol: ImageVector, action: () -> Unit) {
                DropdownMenuItem(
                    text = { Text(stringResource(id), fontFamily = FontFamily.SansSerif, fontSize = 15.sp) },
                    trailingIcon = { Icon(symbol, null, Modifier.size(21.dp)) },
                    onClick = { open = false; action() }
                )
            }
            for (page in listOf(StudioPage.Takes, StudioPage.Devices, StudioPage.Response)) {
                item(page.title, page.icon) { ui.page = page }
            }
            StudioSeparator()
            item(R.string.studio_show_compare, if (ui.compare) Icons.Default.Check else Icons.Default.Compare) {
                ui.showComparison(!ui.compare)
            }
            item(R.string.studio_undo, Icons.AutoMirrored.Filled.Undo) { vm.undo(false) }
            item(R.string.studio_redo, Icons.AutoMirrored.Filled.Redo) { vm.undo(true) }
            if (vm.frame.value.offset != null) {
                item(R.string.studio_review, Icons.Default.History) { ui.history = true }
            }
        }
    }
}

@Composable
private fun Control(
    label: String,
    modifier: Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    longClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    stopIndicator: Boolean = false,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(11.dp)
    val ink = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
        color == MaterialTheme.colorScheme.primary -> MaterialTheme.colorScheme.onPrimary
        else -> Color.White
    }
    Surface(
        modifier = modifier.height(42.dp).clip(shape).combinedClickable(
            enabled = enabled, role = Role.Button, onClick = onClick,
            onLongClick = longClick, onLongClickLabel = longClickLabel
        ),
        shape = shape,
        color = if (enabled) color else studioFill,
        border = BorderStroke(.7.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .07f))
    ) {
        Row(Modifier.padding(horizontal = 3.dp), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically) {
            if (stopIndicator) Icon(Icons.Default.Stop, null, Modifier.size(14.dp), tint = ink)
            BasicText(
                text = label, maxLines = 1, softWrap = false,
                style = TextStyle(color = ink,
                    fontFamily = FontFamily.SansSerif, fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.Medium),
                autoSize = TextAutoSize.StepBased(10.sp, 15.sp, .5.sp)
            )
        }
    }
}

@Composable
internal fun StudioTransport(
    vm: AudioEngineViewModel,
    ui: StudioUi,
    state: PortraitSettingsState,
    actions: PortraitSettingsActions,
    showList: () -> Unit
) {
    val saving by vm.saving.collectAsStateWithLifecycle()
    val settings by vm.options.collectAsStateWithLifecycle()
    val frame by vm.frame.collectAsStateWithLifecycle()
    val paused = frame.offset != null
    val recording = state.isRecording
    val running = state.isRunning || state.useImportedSignal
    val canRecord = running && !state.useTestSignal && !saving
    val capturing = running || state.useTestSignal
    var confirmStop by remember { mutableStateOf(false) }
    LaunchedEffect(paused) { if (!paused) ui.history = false }
    LaunchedEffect(recording, running) {
        if (!recording) confirmStop = false
        ui.recordingPanel = false
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        Control(stringResource(if (capturing) R.string.action_stop else R.string.action_start),
            Modifier.weight(1f).testTag("capture-action"),
            color = if (capturing) Color(0xffc62828) else Color(0xff2e7d32), enabled = !saving) {
            if (recording) confirmStop = true else actions.onStartStopAction()
        }
        Box(Modifier.weight(1.12f)) {
            val label = when {
                saving -> "…"
                recording -> {
                    val ms by vm.recordingDurationMs.collectAsStateWithLifecycle()
                    String.format(Locale.US, "%02d:%02d", ms / 60000, ms / 1000 % 60)
                }
                ui.interval -> stringResource(R.string.studio_segment)
                else -> stringResource(R.string.action_record)
            }
            val stopLabel = stringResource(if (ui.interval) R.string.studio_end else R.string.studio_stop_recording)
            Control(label, Modifier.fillMaxWidth().testTag("studio-record").semantics {
                if (recording) contentDescription = stopLabel
            }, color = if (recording) Color(0xffc62828) else MaterialTheme.colorScheme.primary,
                enabled = canRecord || recording, stopIndicator = recording,
                longClick = { ui.recordingPanel = true },
                longClickLabel = stringResource(R.string.studio_record_controls)) {
                actions.onRecordAction(if (!recording && ui.interval) settings.lead else 0)
            }
            if (ui.recordingPanel) RecordingPopover(
                vm, ui.interval,
                start = actions.onRecordAction,
                stop = vm::stopRecording, close = { ui.recordingPanel = false }
            )
        }
        Control(stringResource(if (state.isMonitoring) R.string.monitor_off else R.string.monitor_on),
            Modifier.weight(1.06f), enabled = running && !state.useTestSignal) {
            actions.onMonitoringToggle()
        }
        Control(stringResource(if (state.isImportingAudio) R.string.importing else R.string.load_audio),
            Modifier.weight(1.15f).testTag("import-audio"),
            enabled = !recording && !state.isImportingAudio, onClick = actions.onImportAudio)
        Box {
            IconButton(
                onClick = {
                    vm.freeze()
                    ui.history = vm.frame.value.offset != null
                },
                modifier = Modifier.size(38.dp).testTag("scope-pause"),
                enabled = running && !state.useTestSignal && settings.seconds > 0
            ) {
                Icon(if (paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                    stringResource(if (paused) R.string.studio_resume_waveform else R.string.studio_pause_waveform))
            }
            if (paused && ui.history) HistoryPopover(vm, frame) { ui.history = false }
        }
        IconButton(onClick = showList, modifier = Modifier.size(38.dp),
            enabled = state.recordings.isNotEmpty()) {
            Icon(painterResource(R.drawable.ic_list), stringResource(R.string.list_title))
        }
    }
    if (confirmStop && recording) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(R.string.studio_still_recording)) },
            confirmButton = {
                TextButton({ confirmStop = false; actions.onStartStopAction() }) {
                    Text(stringResource(R.string.studio_stop_both), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton({ confirmStop = false }) { Text(stringResource(R.string.studio_keep_recording)) }
            }
        )
    }
}
