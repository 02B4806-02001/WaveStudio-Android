package org.mhrri.wavestudio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.*

@Composable
internal fun WaveformSection(vm: AudioEngineViewModel, ui: StudioUi, trigger: Boolean, toggle: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val rotation by animateFloatAsState(if (expanded) 90f else 0f, label = "waveform-disclosure")
    val options by vm.options.collectAsStateWithLifecycle()
    val frame by vm.frame.collectAsStateWithLifecycle()
    val manual by vm.windowMs.collectAsStateWithLifecycle()
    val span = if (options.timebase && frame.span > 0f) frame.span else manual
    val title = stringResource(R.string.studio_display_settings)
    val status = stringResource(if (expanded) R.string.common_collapse else R.string.common_expand)
    Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp), shape = RoundedCornerShape(13.dp),
        color = if (studioDark) studioGroup else Color(0xfff0f1f6)) {
        Column {
            Row(Modifier.fillMaxWidth().testTag("scope-disclosure")
                .semantics { stateDescription = status }.clickable { expanded = !expanded }
                .heightIn(min = 44.dp).padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(title, Modifier.weight(1f), fontFamily = FontFamily.SansSerif, fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold)
                if (!expanded) {
                    val hint = if (options.timebase) stringResource(R.string.studio_auto) + " · " else ""
                    StudioNumber(hint + "%.1f ms".format(span))
                }
                Icon(Icons.Default.ChevronRight, null, Modifier.size(21.dp).rotate(rotation), tint = studioAccent)
            }
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudioSeparator()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        StudioToggle("Trigger", trigger, toggle)
                        Spacer(Modifier.weight(1f))
                        RateMenu(vm)
                        IconButton({ ui.page = StudioPage.Scope }, Modifier.size(38.dp).testTag("scope-options")) {
                            Icon(Icons.Default.Tune, stringResource(R.string.studio_scope_options),
                                Modifier.size(21.dp), tint = studioAccent)
                        }
                    }
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            if (options.timebase) {
                                StudioLabel(stringResource(R.string.studio_periods), Modifier.weight(1f))
                                StudioNumber("%.1f ×".format(options.cycles))
                            } else {
                                val value = "%.1f".format(java.util.Locale.US, manual).removeSuffix(".0")
                                ClickToEditNumberText(
                                    text = stringResource(R.string.time_window_value_ms, value),
                                    initialText = value,
                                    title = stringResource(R.string.time_window_set_title),
                                    unit = "ms",
                                    parseAndClamp = { text ->
                                        text.trim().replace(',', '.').toFloatOrNull()
                                            ?.takeIf { it.isFinite() }?.coerceIn(5f, 120f)
                                    },
                                    onValue = vm::updateTimeSlider,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.SansSerif),
                                    modifier = Modifier.weight(1f).testTag("window-value"),
                                    trailingIcon = {
                                        InfoIconButton(stringResource(R.string.time_window_info_title),
                                            stringResource(R.string.time_window_info_message))
                                    }
                                )
                                ResetIconButton(
                                    onClick = { vm.updateTimeSlider(20f) },
                                    modifier = Modifier.size(32.dp).testTag("window-reset"),
                                    contentDescriptionRes = R.string.studio_reset_window
                                )
                            }
                            StudioToggle(stringResource(R.string.studio_timebase), options.timebase) {
                                vm.configure(options.copy(timebase = !options.timebase))
                            }
                        }
                        if (options.timebase) {
                            val label = stringResource(R.string.studio_periods)
                            StudioSlider(options.cycles, { vm.configure(options.copy(cycles = round(it * 10) / 10)) },
                                .5f..3f, Modifier.fillMaxWidth().semantics { contentDescription = label })
                        } else {
                            val label = stringResource(R.string.studio_window)
                            StudioSlider(ln(manual), { vm.updateTimeSlider(exp(it).coerceIn(5f, 120f)) },
                                ln(5f)..ln(120f), Modifier.fillMaxWidth().semantics { contentDescription = label })
                        }
                    }
                    ZoomLine(vm, true, frame, options)
                    ZoomLine(vm, false, frame, options)
                }
            }
        }
    }
}

@Composable
private fun StudioLabel(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier, fontFamily = FontFamily.SansSerif, fontSize = 15.sp,
        lineHeight = 19.sp, fontWeight = FontWeight.Normal)
}

@Composable
private fun ZoomLine(vm: AudioEngineViewModel, input: Boolean, f: ScopeFrame, c: ScopeConfig) {
    val automatic = if (input) c.autoIn else c.autoOut
    val manual by (if (input) vm.ampScale else vm.outputScale).collectAsStateWithLifecycle()
    val actual = if (!automatic) manual else if (input) f.scaleIn else f.scaleOut
    val title = stringResource(if (input) R.string.studio_zoom_in else R.string.studio_zoom_out)
    fun setScale(value: Float) {
        if (input) vm.updateAmpSlider(value) else vm.outputScale.value = value
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StudioLabel(title, Modifier.weight(1f))
            StudioNumber("%.2f×".format(actual))
            IconButton(onClick = { setScale(1f) }, enabled = !automatic, modifier = Modifier.size(38.dp)) {
                Icon(Icons.Default.RestartAlt, stringResource(R.string.common_reset) + title,
                    Modifier.size(19.dp), tint = if (automatic) studioSecondary.copy(alpha = .38f) else studioAccent)
            }
            StudioToggle(stringResource(R.string.studio_auto), automatic) {
                if (automatic) setScale(actual)
                vm.configure(if (input) c.copy(autoIn = !automatic) else c.copy(autoOut = !automatic))
            }
        }
        if (!automatic) StudioSlider(log10(manual), { setScale(10f.pow(it).coerceIn(.1f, 100f)) },
            -1f..2f, Modifier.fillMaxWidth().semantics { contentDescription = title })
    }
}

@Composable
internal fun GroupTitle(label: String) {
    Text(label, Modifier.padding(start = 14.dp, top = 9.dp), color = studioSecondary,
        fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
}

@Composable
internal fun ScopeOptionsForm(vm: AudioEngineViewModel) {
    val c by vm.options.collectAsStateWithLifecycle()
    val f by vm.frame.collectAsStateWithLifecycle()
    GroupTitle(stringResource(R.string.studio_readings))
    StudioGroup {
        FormSwitch(stringResource(R.string.studio_meters) + " · dBFS", c.meters) {
            vm.configure(c.copy(meters = it))
        }
        StudioSeparator()
        FormSwitch(stringResource(R.string.studio_frequency), c.frequency) { vm.configure(c.copy(frequency = it)) }
    }
    GroupTitle(stringResource(R.string.studio_scaling))
    StudioGroup {
        SettingSlider(stringResource(R.string.studio_target_height), "%.0f%%".format(c.height*100),
            c.height, 0.3f..0.98f) { vm.configure(c.copy(height = round(it * 100) / 100)) }
        StudioSeparator()
        SettingSlider(stringResource(R.string.studio_attack), "%.2f s".format(c.speed),
            ln(c.speed), ln(.05f)..ln(2f)) { vm.configure(c.copy(speed = round(exp(it) * 100) / 100)) }
        StudioSeparator()
        SettingSlider(stringResource(R.string.studio_threshold), "%.0f dBFS".format(c.floor),
            c.floor, -96f..-20f) { vm.configure(c.copy(floor = round(it))) }
        StudioSeparator()
        SettingSlider(stringResource(R.string.studio_maximum), "%.0f×".format(c.ceiling),
            ln(c.ceiling), 0f..ln(100f)) { vm.configure(c.copy(ceiling = round(exp(it)))) }
    }
    if (c.meters) {
        GroupTitle(stringResource(R.string.studio_meter_log))
        StudioGroup {
            for ((name, m) in listOf("IN" to f.inputLevel, "OUT" to f.outputLevel)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.width(48.dp), color = studioSecondary, fontSize = 13.sp)
                    StudioNumber(if (m.hold > 0) "%.1f dBFS".format(20 * log10(m.hold)) else "— dBFS")
                    Spacer(Modifier.weight(1f))
                    Text((if (name == "IN") "CLIP " else "OVER ") + m.clips,
                        fontSize = 13.sp, color = if (m.clips > 0) Color(0xffff453a) else studioSecondary)
                }
                StudioSeparator()
            }
            TextButton(onClick = vm::clearPeaks, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.studio_clear), color = studioAccent, fontFamily = FontFamily.SansSerif)
            }
        }
    }
    var details by remember { mutableStateOf(false) }
    TextButton({ details = !details }) {
        Text(stringResource(R.string.studio_diagnostics), color = studioAccent, fontFamily = FontFamily.SansSerif)
    }
    if (details) CaptureDiagnosticsLine(audioViewModel = vm)
}

@Composable
internal fun SettingSlider(label: String, reading: String, value: Float, range: ClosedFloatingPointRange<Float>,
                           change: (Float) -> Unit) {
    Column(Modifier.padding(vertical = 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StudioLabel(label, Modifier.weight(1f))
            StudioNumber(reading)
        }
        StudioSlider(value, change, range, Modifier.fillMaxWidth().semantics { contentDescription = label })
    }
}
