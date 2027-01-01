package org.mhrri.wavestudio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import java.util.Locale
import kotlin.math.max

private data class Pointer(val center: Int = 0, val above: Boolean = true)

/** The arrow tracks the anchor even when the card has to slide away from a screen edge. */
@Composable
private fun StudioPopover(
    tag: String,
    width: Dp,
    close: () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val gutter = with(density) { 10.dp.roundToPx() }
    val arrow = with(density) { 9.dp.toPx() }
    val radius = with(density) { 16.dp.toPx() }
    var pointer by remember { mutableStateOf(Pointer()) }
    val position = remember(gutter) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val x = (anchorBounds.center.x - popupContentSize.width / 2)
                    .coerceIn(0, max(0, windowSize.width - popupContentSize.width))
                val above = anchorBounds.top >= popupContentSize.height ||
                    anchorBounds.top >= windowSize.height - anchorBounds.bottom
                val y = if (above) anchorBounds.top - popupContentSize.height else anchorBounds.bottom
                pointer = Pointer(anchorBounds.center.x - x - gutter, above)
                return IntOffset(x, y.coerceIn(0, max(0, windowSize.height - popupContentSize.height)))
            }
        }
    }
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val fill = if (dark) Color(0xFA29292E) else Color(0xFAFFFFFF)
    val edge = if (dark) Color.White.copy(alpha = .15f) else Color.Black.copy(alpha = .08f)
    val maxWidth = (LocalConfiguration.current.screenWidthDp - 20).coerceAtLeast(1).dp
    Popup(position, onDismissRequest = close, properties = PopupProperties(focusable = true)) {
        val tip = pointer
        val shape = remember(tip, arrow, radius) {
            GenericShape { size, _ ->
                val t = if (tip.above) 0f else arrow
                val b = if (tip.above) size.height - arrow else size.height
                val w = size.width
                val r = minOf(radius, w / 4, (b - t) / 2)
                val a = minOf(arrow, w / 4)
                val x = tip.center.toFloat().coerceIn(r + a, w - r - a)
                moveTo(r, t)
                if (!tip.above) {
                    lineTo(x - a, t)
                    lineTo(x, 0f)
                    lineTo(x + a, t)
                }
                lineTo(w - r, t)
                quadraticTo(w, t, w, t + r)
                lineTo(w, b - r)
                quadraticTo(w, b, w - r, b)
                if (tip.above) {
                    lineTo(x + a, b)
                    lineTo(x, size.height)
                    lineTo(x - a, b)
                }
                lineTo(r, b)
                quadraticTo(0f, b, 0f, b - r)
                lineTo(0f, t + r)
                quadraticTo(0f, t, r, t)
                this.close()
            }
        }
        Box(
            Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                .width(minOf(width, maxWidth)).testTag(tag)
                .shadow(10.dp, shape).background(fill, shape).border(.6.dp, edge, shape)
                .padding(top = if (tip.above) 0.dp else 9.dp, bottom = if (tip.above) 9.dp else 0.dp)
        ) { content() }
    }
}

@Composable
internal fun HistoryPopover(vm: AudioEngineViewModel, f: ScopeFrame, close: () -> Unit) {
    val offset = (f.offset ?: 0f).coerceIn(0f, f.available.coerceAtLeast(0f))
    val positionLabel = stringResource(R.string.studio_history_position)
    val reset = stringResource(R.string.studio_history_zero)
    StudioPopover("history-popover", 260.dp, close) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudioSlider(
                offset, { vm.review(it) }, 0f..max(.001f, f.available),
                Modifier.weight(1f).testTag("history-slider").semantics { contentDescription = positionLabel },
                compact = true,
            )
            Text(
                String.format(Locale.US, "−%.3f s", offset),
                Modifier.width(with(LocalDensity.current) { 73.sp.toDp() })
                    .testTag("history-zero").clickable(onClickLabel = reset) { vm.review(0f) }
                    .padding(vertical = 8.dp),
                fontSize = 13.sp, fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                color = studioAccent, maxLines = 1,
            )
        }
    }
}

private val RecordRed = Color(0xFFFF3B30)

@Composable
internal fun RecordingPopover(
    vm: AudioEngineViewModel,
    interval: Boolean,
    start: (Int) -> Unit,
    stop: () -> Unit,
    close: () -> Unit,
) {
    val recording by vm.isRecording.collectAsState()
    val saving by vm.saving.collectAsState()
    val running by vm.isRunning.collectAsState()
    val test by vm.useTestSignal.collectAsState()
    val options by vm.options.collectAsState()
    val markers by vm.markerCount.collectAsState()
    val enabled = !saving && (recording || (running && !test))
    val action = when {
        interval && recording -> R.string.studio_end
        interval -> R.string.studio_start
        recording -> R.string.action_stop
        else -> R.string.action_start
    }
    StudioPopover("recording-popover", 232.dp, close) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            RecordingClock(vm, recording)
            RecordingTrace(vm)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = {
                        if (recording) stop() else start(if (interval) options.lead else 0)
                        close()
                    },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).testTag("recording-action"),
                    shape = RoundedCornerShape(9.dp),
                    color = when {
                        !enabled -> MaterialTheme.colorScheme.surfaceVariant
                        recording -> RecordRed
                        else -> Color(0xFF007AFF)
                    },
                    contentColor = if (enabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Box(Modifier.heightIn(min = 38.dp).padding(6.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(action), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (recording || (!interval && options.seconds > 0)) {
                    val label = if (recording) stringResource(R.string.studio_add_marker, markers)
                        else stringResource(R.string.studio_preroll, options.seconds)
                    Surface(
                        onClick = {
                            if (recording) vm.mark() else {
                                start(options.seconds)
                                close()
                            }
                        },
                        enabled = enabled,
                        modifier = Modifier.testTag(if (recording) "recording-mark" else "recording-preroll")
                            .semantics { contentDescription = label },
                        shape = RoundedCornerShape(9.dp),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .075f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            Modifier.heightIn(min = 38.dp).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(if (recording) Icons.Default.Flag else Icons.Default.History,
                                null, Modifier.size(17.dp))
                            Text(if (recording) markers.toString() else "${options.seconds}s",
                                fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingClock(vm: AudioEngineViewModel, recording: Boolean) {
    val elapsed by vm.recordingDurationMs.collectAsState()
    val ms = if (recording) elapsed else 0L
    Text(
        String.format(Locale.US, "%02d:%02d.%02d", ms / 60000, ms / 1000 % 60, ms / 10 % 100),
        color = if (recording) RecordRed else MaterialTheme.colorScheme.onSurface,
        fontSize = 20.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun RecordingTrace(vm: AudioEngineViewModel) {
    // Use only fresh processed peaks. Scrubbing a frozen frame must not feed the live trace.
    val peaks = remember { mutableStateListOf<Float>() }
    val frame by vm.frame.collectAsState()
    val paused by vm.importedSignalPaused.collectAsState()
    val shape = RoundedCornerShape(10.dp)
    val ink = MaterialTheme.colorScheme.onSurface
    val panel = Modifier.width(170.dp).height(56.dp).clip(shape)
        .background(ink.copy(alpha = .045f)).border(.7.dp, ink.copy(alpha = .08f), shape)
    LaunchedEffect(vm) {
        var lastFrame = -1L
        vm.frame.collect { current ->
            if (current.offset != null || vm.importedSignalPaused.value || current.output.isEmpty()) {
                peaks.clear()
            } else if (current.endSample != lastFrame) {
                lastFrame = current.endSample
                if (peaks.size == 60) peaks.removeAt(0)
                peaks.add(current.outputLevel.peak)
            }
        }
    }
    if (frame.offset != null || paused) {
        Box(panel, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.studio_trace_frozen), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val description = stringResource(R.string.studio_live_output_peaks)
    Canvas(panel.semantics { contentDescription = description }) {
        val mid = size.width / 2f
        val y = size.height / 2f
        drawRect(RecordRed.copy(alpha = .04f), size = Size(mid, size.height))
        drawLine(ink.copy(alpha = .12f), Offset(0f, y), Offset(mid, y), 1.dp.toPx())
        drawLine(RecordRed, Offset(mid, 4.dp.toPx()), Offset(mid, size.height - 4.dp.toPx()), 1.5.dp.toPx())
        val amplitude = max(.05f, peaks.maxOrNull() ?: 0f)
        val step = (mid - 6.dp.toPx()) / max(1, peaks.size)
        val bar = minOf(3.dp.toPx(), step * .72f)
        peaks.forEachIndexed { i, peak ->
            val h = max(1.dp.toPx(), peak / amplitude * y * .92f)
            val x = mid - (peaks.size - i) * step + (step - bar) / 2
            drawRoundRect(RecordRed, Offset(x, y - h), Size(bar, 2 * h), CornerRadius(bar / 2))
        }
    }
}
