package org.mhrri.wavestudio

import android.content.Context
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.math.*

@Composable
internal fun FullscreenModeMenu(spectrum: Boolean, onChange: (Boolean) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(stringResource(if (spectrum) R.string.spectrum_mode else R.string.spectrum_waveform) + " ▾", color = Color.White) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.spectrum_waveform)) }, onClick = { expanded = false; onChange(false) })
            DropdownMenuItem(text = { Text(stringResource(R.string.spectrum_mode)) }, onClick = { expanded = false; onChange(true) })
        }
    }
}

@Composable
internal fun FullscreenSpectrumView(
    audio: AudioEngineViewModel,
    samples: FloatArray,
    amplitude: Float,
    windowMs: Float,
    ampMin: Float,
    ampMax: Float,
    windowMin: Float,
    windowMax: Float,
    locked: Boolean,
    onToggleLock: () -> Unit,
    onAmplitude: (Float) -> Unit,
    onWindow: (Float) -> Unit,
    onWaveform: () -> Unit,
    onPortrait: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val prefs = remember { context.getSharedPreferences("spectrum_display", Context.MODE_PRIVATE) }
    var sensitivity by remember { mutableFloatStateOf(prefs.getFloat("sensitivity", 20f).coerceIn(0f, 100f)) }
    var viewport by remember {
        mutableStateOf(SpectrumViewport(
            seconds = prefs.getFloat("seconds", 20f).coerceIn(5f, 40f),
        ).upper(prefs.getFloat("upper", 20000f)).lower(prefs.getFloat("lower", 40f)))
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var overlayWidth by rememberSaveable { mutableFloatStateOf(320f) }
    var dragX by rememberSaveable { mutableFloatStateOf(0f) }
    var dragY by rememberSaveable { mutableFloatStateOf(0f) }
    val waveformLabel = stringResource(R.string.spectrum_waveform)
    val model = remember { LiveSpectrumModel() }
    val owner = LocalLifecycleOwner.current
    val revision by model.revision.collectAsStateWithLifecycle()
    val testSignal by audio.useTestSignal.collectAsStateWithLifecycle()
    val running by audio.isRunning.collectAsStateWithLifecycle()
    val imported by audio.useImportedSignal.collectAsStateWithLifecycle()
    LaunchedEffect(model, owner, testSignal, running, imported) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            model.setSensitivity(sensitivity.roundToInt())
            model.start(this)
            audio.spectrumConsumer = model
            try { awaitCancellation() } finally {
                if (audio.spectrumConsumer === model) audio.spectrumConsumer = null
                withContext(NonCancellable) { model.stop() }
            }
        }
    }
    fun save() {
        prefs.edit().putFloat("sensitivity", sensitivity).putFloat("lower", viewport.lowerHz)
            .putFloat("upper", viewport.upperHz).putFloat("seconds", viewport.seconds).apply()
    }
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val containerWidth = with(density) { maxWidth.toPx() }
        val containerHeight = with(density) { maxHeight.toPx() }
        AndroidView(
            factory = { SpectrumPlotView(it, model) },
            update = { it.viewport = viewport; it.revision = revision; it.invalidate() },
            modifier = Modifier.fillMaxSize(),
        )
        for (i in 0..4) {
                val fraction = 0.16f + i * 0.18f
                val hz = viewport.frequency(fraction)
                Text(if (hz >= 1000) "%.1f kHz".format(hz / 1000) else "%.0f Hz".format(hz),
                    color = Color.White, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.offset { IntOffset(8.dp.roundToPx(), (containerHeight * fraction).roundToInt()) }
                        .background(Color.Black.copy(alpha = 0.55f)))
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("−%.0f s".format(viewport.seconds), color = Color.White)
        }
        if (!expanded) {
            val cardWidth = minOf(maxWidth, overlayWidth.dp)
            val cardHeight = minOf(maxHeight, 72.dp)
            val travelX = (containerWidth - with(density) { cardWidth.toPx() }).coerceAtLeast(0f)
            val travelY = (containerHeight - with(density) { cardHeight.toPx() }).coerceAtLeast(0f)
            val defaultX = (travelX - with(density) { 16.dp.toPx() }).coerceAtLeast(0f)
            val defaultY = (travelY - with(density) { 8.dp.toPx() }).coerceAtLeast(0f)
            val shape = RoundedCornerShape(10.dp)
            WaveformView(samples, amplitude, Color.White,
                modifier = Modifier.offset {
                    IntOffset((defaultX + dragX).coerceIn(0f, travelX).roundToInt(),
                        (defaultY + dragY).coerceIn(0f, travelY).roundToInt())
                }.size(cardWidth, cardHeight).clip(shape)
                    .background(Color.Black.copy(alpha = 0.80f))
                    .border(0.8.dp, Color.White.copy(alpha = 0.18f), shape)
                    .semantics { contentDescription = waveformLabel }
                    .pointerInput(locked, travelX, travelY, defaultX, defaultY) {
                        if (!locked) detectDragGestures { change, drag ->
                            change.consume()
                            dragX = ((defaultX + dragX).coerceIn(0f, travelX) + drag.x)
                                .coerceIn(0f, travelX) - defaultX
                            dragY = ((defaultY + dragY).coerceIn(0f, travelY) + drag.y)
                                .coerceIn(0f, travelY) - defaultY
                        }
                    })
        }
        Row(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!locked) {
                OutlinedButton(onClick = onPortrait) { Text(stringResource(R.string.mode_normal), color = Color.White) }
                FullscreenModeMenu(true) { onWaveform() }
            }
        }
        Row(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!locked) OutlinedIconButton(onClick = { expanded = !expanded }) {
                Icon(painterResource(R.drawable.ic_settings_custom), stringResource(R.string.spectrum_settings), tint = Color.White)
            }
            OutlinedButton(onClick = { expanded = false; onToggleLock() }) { Text(stringResource(if (locked) R.string.unlock else R.string.lock), color = Color.White) }
        }
        if (expanded && !locked) {
            Column(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(top = 68.dp, end = 12.dp, bottom = 30.dp)
                .width(320.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xEE222222))
                .verticalScroll(rememberScrollState()).padding(12.dp)) {
                Text(stringResource(R.string.spectrum_sensitivity, sensitivity.roundToInt()), color = Color.White)
                Slider(sensitivity, { sensitivity = it }, valueRange = 0f..100f,
                    onValueChangeFinished = { model.setSensitivity(sensitivity.roundToInt()); save() })
                Text(stringResource(R.string.spectrum_min_frequency, viewport.lowerHz), color = Color.White)
                Slider(ln(viewport.lowerHz), { viewport = viewport.lower(exp(it)) }, valueRange = ln(40f)..ln(20000f), onValueChangeFinished = { save() })
                Text(stringResource(R.string.spectrum_max_frequency, viewport.upperHz), color = Color.White)
                Slider(ln(viewport.upperHz), { viewport = viewport.upper(exp(it)) }, valueRange = ln(40f)..ln(20000f), onValueChangeFinished = { save() })
                Text(stringResource(R.string.spectrum_time_seconds, viewport.seconds), color = Color.White)
                Slider(viewport.seconds, { viewport = viewport.copy(seconds = it) }, valueRange = 5f..40f, onValueChangeFinished = { save() })
                HorizontalDivider()
                Text(stringResource(R.string.spectrum_waveform), color = Color.White)
                Text(stringResource(R.string.spectrum_overlay_size), color = Color.White)
                Slider(overlayWidth, { overlayWidth = it }, valueRange = 140f..500f)
                WaveformStepper(
                    label = stringResource(R.string.spectrum_time_label),
                    value = "%.1f ms".format(windowMs),
                    canDecrease = windowMs > windowMin, canIncrease = windowMs < windowMax,
                ) { direction ->
                    val ratio = windowMax.toDouble() / windowMin
                    val index = (30 * ln(windowMs.coerceIn(windowMin, windowMax) / windowMin) / ln(ratio)).roundToInt()
                    val next = (index + direction).coerceIn(0, 30)
                    onWindow((windowMin * ratio.pow(next / 30.0)).toFloat().coerceIn(windowMin, windowMax))
                }
                WaveformStepper(
                    label = stringResource(R.string.spectrum_amplitude_label),
                    value = "×%.2f".format(amplitude),
                    canDecrease = amplitude > ampMin, canIncrease = amplitude < ampMax,
                ) { direction ->
                    val target = if (direction < 0) {
                        waveformZoomSteps.lastOrNull { it < amplitude - 0.0001f } ?: ampMin
                    } else {
                        waveformZoomSteps.firstOrNull { it > amplitude + 0.0001f } ?: ampMax
                    }
                    onAmplitude(target.coerceIn(ampMin, ampMax))
                }
            }
        }
    }
}

private val waveformZoomSteps = floatArrayOf(
    0.6f, 0.8f, 1f, 1.2f, 1.4f, 1.6f, 1.8f, 2f, 2.4f, 2.8f, 3.2f, 3.6f, 4f,
    4.5f, 5f, 5.5f, 6f, 6.5f, 7f, 7.5f, 8f, 9f, 10f, 12f, 14f, 16f, 18f,
    20f, 22f, 24f, 26f, 28f, 30f,
)

@Composable
private fun WaveformStepper(label: String, value: String, canDecrease: Boolean, canIncrease: Boolean, onStep: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, modifier = Modifier.weight(1f))
        WaveformStepButton("−", label, canDecrease) { onStep(-1) }
        Box(Modifier.widthIn(min = 74.dp), contentAlignment = Alignment.Center) {
            Text(value, color = Color.White)
        }
        WaveformStepButton("+", label, canIncrease) { onStep(1) }
    }
}

@Composable
private fun WaveformStepButton(symbol: String, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = "$label $symbol" }) {
        Box(Modifier.size(26.dp).background(Color.Black.copy(alpha = 0.55f), androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center) {
            Text(symbol, color = Color.White.copy(alpha = if (enabled) 1f else 0.35f))
        }
    }
}

private class SpectrumPlotView(context: Context, val model: LiveSpectrumModel) : View(context) {
    var viewport = SpectrumViewport()
    var revision = 0L
    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(android.graphics.Color.BLACK)
        model.draw(canvas, width, height, viewport)
    }
}
