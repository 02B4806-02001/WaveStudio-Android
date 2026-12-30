package org.mhrri.wavestudio

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.*
import kotlinx.coroutines.launch

@Composable
private fun Strip(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        content = content,
    )
}

@Composable
private fun Key(label: String, on: Boolean = false, enabled: Boolean = true, click: () -> Unit) {
    val color =
        if (on) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant
    Surface(onClick = click, enabled = enabled, shape = MaterialTheme.shapes.small, color = color) {
        Text(
            label,
            Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) Color.Unspecified else MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
private fun Option(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change)
    }
}

@Composable
private fun Adjust(
    name: String,
    v: Float,
    range: ClosedFloatingPointRange<Float>,
    change: (Float) -> Unit,
) {
    Text(name, style = MaterialTheme.typography.labelLarge)
    Slider(v, change, valueRange = range)
}

private fun db(x: Float) = if (x <= 0) "−∞" else "%.1f".format(20 * log10(x))

@Composable
internal fun LevelStrip(m: Meter, clear: () -> Unit) {
    val alert = MaterialTheme.colorScheme.error
    val normal = MaterialTheme.colorScheme.primary
    Column(
        Modifier.width(90.dp).clickable(onClick = clear),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            db(m.peak) + " dBFS" + if (m.clips > 0) " !" else "",
            style = MaterialTheme.typography.labelSmall,
            color = if (m.clips > 0) alert else normal,
        )
        Canvas(Modifier.fillMaxWidth().height(5.dp)) {
            fun x(v: Float) = size.width * (1 + 20 * log10(max(v, .0001f)) / 60).coerceIn(0f, 1f)
            drawRect(normal.copy(alpha = .12f))
            drawRect(normal.copy(alpha = .4f), size = Size(x(m.peak), size.height))
            drawRect(normal, size = Size(x(m.rms), size.height))
            val marker = 1.5.dp.toPx().coerceAtMost(size.width)
            drawRect(
                if (m.hold >= 1) alert else normal,
                topLeft = Offset((x(m.hold) - marker / 2).coerceIn(0f, size.width - marker), 0f),
                size = Size(marker, size.height),
            )
        }
    }
}

@Composable
internal fun StudioBar(vm: AudioEngineViewModel, trigger: Boolean, toggle: () -> Unit) {
    val context = LocalContext.current
    val c by vm.options.collectAsState()
    val f by vm.frame.collectAsState()
    val running by vm.isRunning.collectAsState()
    val test by vm.useTestSignal.collectAsState()
    val rec by vm.isRecording.collectAsState()
    val count by vm.markerCount.collectAsState()
    val ask by vm.routes.ask.collectAsState()
    var page by remember { mutableIntStateOf(-1) }
    var scrub by remember { mutableStateOf(false) }
    val paused = f.offset != null
    LaunchedEffect(paused) { if (!paused) scrub = false }
    Strip {
        Key(stringResource(R.string.studio_tools), page >= 0) { page = 0 }
        if (rec) Key(stringResource(R.string.studio_mark, count), true) { vm.mark() }
        Key(if (paused) stringResource(R.string.studio_resume) else stringResource(R.string.studio_pause), paused, running && !test && c.seconds > 0) {
            vm.freeze()
            scrub = !paused
        }
        if (paused) Key(stringResource(R.string.studio_review)) { scrub = true }
        Key("TRG", trigger) { toggle() }
        Key(if (c.timebase) stringResource(R.string.studio_cycles, c.cycles) else stringResource(R.string.studio_timebase), c.timebase) {
            vm.configure(c.copy(timebase = !c.timebase))
        }
        if (c.frequency)
            Text(
                f.hz?.let { "%.2f Hz · %.2f ms".format(it, 1000 / it) } ?: "— Hz",
                style = MaterialTheme.typography.labelMedium,
            )
        Key(stringResource(R.string.studio_segment)) { page = 2 }
        Key(stringResource(R.string.studio_devices)) { page = 1 }
    }
    if (scrub && paused)
        androidx.compose.ui.window.Popup(
            alignment = Alignment.TopCenter,
            offset = androidx.compose.ui.unit.IntOffset(0, with(androidx.compose.ui.platform.LocalDensity.current){ (-110).dp.roundToPx() }),
            onDismissRequest = { scrub = false },
        ) {
            Surface(
                shape = MaterialTheme.shapes.large,
                tonalElevation = 8.dp,
                shadowElevation = 6.dp,
            ) {
                Column(Modifier.width(280.dp).padding(14.dp)) {
                    Adjust(
                        "−%.3f s".format(f.offset),
                        -(f.offset ?: 0f),
                        -max(.001f, f.available)..0f,
                    ) {
                        vm.review(-it)
                    }
                }
            }
        }
    if (ask)
        AlertDialog(
            onDismissRequest = { vm.routes.ask.value = false },
            title = { Text(stringResource(R.string.studio_missing)) },
            text = { Text(stringResource(R.string.studio_retry)) },
            confirmButton = {
                TextButton({
                    vm.routes.ask.value = false
                    vm.startEngine(context, true)
                }) {
                    Text(stringResource(R.string.studio_local))
                }
            },
            dismissButton = {
                TextButton({
                    vm.routes.ask.value = false
                    page = 1
                }) {
                    Text(stringResource(R.string.studio_choose))
                }
            },
        )
    if (page >= 0)
        Dialog({ page = -1 }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                Modifier.fillMaxWidth(.95f).fillMaxHeight(.82f),
                shape = MaterialTheme.shapes.extraLarge,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Strip {
                        listOf(stringResource(R.string.studio_scope), stringResource(R.string.studio_devices), stringResource(R.string.studio_takes), stringResource(R.string.studio_profiles), stringResource(R.string.studio_response)).forEachIndexed { i, s ->
                            Key(s, page == i) { page = i }
                        }
                    }
                    key(page) {
                        Column(
                            Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when (page) {
                                0 -> {
                                    val fps by vm.publishRateOption.collectAsState()
                                    Text(stringResource(R.string.studio_fps, fps.hz))
                                    Strip {
                                        AudioEngineViewModel.PublishRateOption.entries.forEach { r
                                            ->
                                            Key(r.hz.toString(), fps == r) {
                                                vm.setPublishRateOption(r)
                                            }
                                        }
                                    }
                                    Option(stringResource(R.string.studio_trigger), trigger) { toggle() }
                                    Option(stringResource(R.string.studio_frequency), c.frequency) {
                                        vm.configure(c.copy(frequency = it))
                                    }
                                    Option(stringResource(R.string.studio_span, f.span), c.timebase) {
                                        vm.configure(c.copy(timebase = it))
                                    }
                                    if (c.timebase)
                                        Adjust(stringResource(R.string.studio_target, c.cycles), c.cycles, .5f..3f) {
                                            vm.configure(c.copy(cycles = round(it * 10) / 10))
                                        }
                                    Option(stringResource(R.string.studio_meters), c.meters) { vm.configure(c.copy(meters = it)) }
                                    if (c.meters) {
                                        listOf("IN" to f.inputLevel, "OUT" to f.outputLevel)
                                            .forEach { (name, m) ->
                                                Text(
                                                    stringResource(R.string.studio_readout, name, db(m.rms), db(m.hold), m.clips),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        Key(stringResource(R.string.studio_clear)) { vm.clearPeaks() }
                                    }
                                    Option(stringResource(R.string.studio_auto_in), c.autoIn) { vm.configure(c.copy(autoIn = it)) }
                                    Option(stringResource(R.string.studio_auto_out), c.autoOut) {
                                        vm.configure(c.copy(autoOut = it))
                                    }
                                    if (c.autoIn || c.autoOut) {
                                        Adjust(
                                            stringResource(R.string.studio_height, (100*c.height).roundToInt()),
                                            c.height,
                                            0.3f..0.98f,
                                        ) {
                                            vm.configure(c.copy(height = it))
                                        }
                                        Adjust(stringResource(R.string.studio_speed, c.speed), c.speed, .05f..2f) {
                                            vm.configure(c.copy(speed = it))
                                        }
                                        Adjust(stringResource(R.string.studio_floor, c.floor.toInt()), c.floor, -96f..-20f) {
                                            vm.configure(c.copy(floor = it))
                                        }
                                        Adjust(stringResource(R.string.studio_ceiling, c.ceiling.toInt()), c.ceiling, 1f..100f) {
                                            vm.configure(c.copy(ceiling = it))
                                        }
                                    }
                                    CaptureDiagnosticsLine(audioViewModel = vm)
                                }
                                1 -> Devices(vm)
                                2 -> Takes(vm) { page = -1 }
                                3 -> Profiles(vm)
                                4 -> Response(vm)
                            }
                        }
                    }
                    TextButton({ page = -1 }, Modifier.align(Alignment.End)) { Text(stringResource(R.string.studio_done)) }
                }
            }
        }
}

@Composable
private fun Devices(vm: AudioEngineViewModel) {
    val r = vm.routes
    val input by r.input.collectAsState()
    val imported by vm.useImportedSignal.collectAsState()
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(r) {
        val subscription = r.watchDevices { revision++ }
        onDispose { subscription() }
    }
    val output by r.output.collectAsState()
    val context = LocalContext.current
    fun label(value: String): String {
        // Translate the label only. Saved device identifiers must survive language changes.
        val prefix = value.substringBefore(" · ")
        val id = when (prefix) {
            "未采集" -> R.string.studio_idle
            "未监听" -> R.string.studio_off_monitor
            "路由待确认" -> R.string.studio_pending
            "本机麦克风" -> R.string.studio_mic
            "扬声器" -> R.string.studio_speaker
            "蓝牙立体声" -> R.string.studio_stereo
            "蓝牙通话" -> R.string.studio_call
            "有线耳机" -> R.string.studio_wired
            else -> return value
        }
        return context.getString(id) + value.removePrefix(prefix)
    }
    val monitoring by vm.isMonitoring.collectAsState()
    Text(if(imported) stringResource(R.string.studio_imported) else stringResource(R.string.studio_input, label(input)))
    Text(stringResource(R.string.studio_output) + " " + if (monitoring) label(output) else stringResource(R.string.studio_off_monitor))
    Text(stringResource(R.string.studio_next), style = MaterialTheme.typography.bodySmall)
    for (mic in listOf(true, false)) {
        var selected by remember(mic) { mutableStateOf(r.preferred(mic)) }
        Text(if (mic) stringResource(R.string.studio_in) else stringResource(R.string.studio_out), style = MaterialTheme.typography.titleMedium)
        val devices = remember(mic,revision) { r.devices(mic).map(r::key).distinct() }
        if(selected.isNotEmpty() && selected !in devices) Text(stringResource(R.string.studio_disconnected, label(selected)))
        (listOf("") + devices).forEach { name ->
            Key((if (name == selected) "✓ " else "") + label(name).ifEmpty { stringResource(R.string.studio_auto) }, name == selected) {
                selected = name
                r.prefs.edit().putString(if (mic) "in" else "out", name).apply()
            }
        }
    }
    var lock by remember { mutableStateOf(r.prefs.getBoolean("lock", true)) }
    Option(stringResource(R.string.studio_lock), lock) {
        lock = it
        r.prefs.edit().putBoolean("lock", it).apply()
    }
    Text(stringResource(R.string.studio_policy))
    var missing by remember { mutableIntStateOf(r.prefs.getInt("missing", 2)) }
    listOf(stringResource(R.string.studio_block), stringResource(R.string.studio_local_warn), stringResource(R.string.studio_ask), stringResource(R.string.studio_local_silent)).forEachIndexed { i, s ->
        Key((if (i == missing) "✓ " else "") + s, i == missing) {
            missing = i
            r.prefs.edit().putInt("missing", i).apply()
        }
    }
}

@Composable
private fun Takes(vm: AudioEngineViewModel, close: () -> Unit) {
    val ctx = LocalContext.current
    val rec by vm.isRecording.collectAsState()
    val running by vm.isRunning.collectAsState()
    val c by vm.options.collectAsState()
    val fmt by vm.recordingFormat.collectAsState()
    val rate by vm.recordingSampleRate.collectAsState()
    val n by vm.markerCount.collectAsState()
    val ms by vm.recordingDurationMs.collectAsState()
    val test by vm.useTestSignal.collectAsState()
    val saving by vm.saving.collectAsState()
    val free by produceState<Long?>(null, fmt, rate, running) {
        while (true) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vm.remainingMinutes(ctx)
            }
            kotlinx.coroutines.delay(3000)
        }
    }
    val bps =
        when (fmt) {
            AudioEngineViewModel.RecordingFormat.WAV ->
                min(rate, if (running) vm.currentRate else rate) * 2
            AudioEngineViewModel.RecordingFormat.AAC256 -> 32000
            else -> 16000
        }
    Strip {
        AudioEngineViewModel.RecordingFormat.entries.forEach { v ->
            Key(v.label, v == fmt, !rec) { vm.setRecordingFormat(v) }
        }
    }
    Text(
        stringResource(R.string.studio_space, bps * 180 / 1e6, free?.toString() ?: "—")
    )
    if (fmt.usesMuxer)
        Text(stringResource(R.string.studio_backup), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.studio_history))
    Strip {
        listOf(0, 5, 10, 20, 30).forEach { s ->
            Key(if (s == 0) stringResource(R.string.studio_off) else "$s s", s == c.seconds, !running) {
                vm.configure(c.copy(seconds = s, lead = min(c.lead, s)))
            }
        }
    }
    if (c.seconds > 0)
        Adjust(stringResource(R.string.studio_lead, c.lead), c.lead.toFloat(), 0f..c.seconds.toFloat()) {
            vm.configure(c.copy(lead = it.roundToInt()))
        }
    Text(stringResource(R.string.studio_normal))
    if (rec) {
        Text("● REC  %.2f s".format(ms / 1000.0))
        Strip {
            Key(stringResource(R.string.studio_mark,n)) { vm.mark() }
            Key(stringResource(R.string.studio_end)) {
                vm.stopRecording()
                close()
            }
        }
    } else {
        Strip {
            Key(if (saving) stringResource(R.string.studio_saving) else stringResource(R.string.studio_start), true, running && !test && !saving) {
                vm.startRecording(ctx, c.lead)
                close()
            }
            if (c.seconds > 0)
                Key(stringResource(R.string.studio_preroll, c.seconds), false, running && !test && !saving) {
                    vm.startRecording(ctx, c.seconds)
                    close()
                }
        }
    }
}

@Composable
private fun Profiles(vm: AudioEngineViewModel) {
    val lib = vm.library
    var entries by remember { mutableStateOf(lib.all.toMap()) }
    var name by remember { mutableStateOf("") }
    var fav by remember {
        mutableStateOf(vm.routes.prefs.getStringSet("favorites", emptySet()).orEmpty())
    }
    val suffix = stringResource(R.string.studio_copy_suffix)
    fun save(key: String, p: FilterPreset) {
        lib.edit().putString(key, p.copy(name = key).toJsonString(false)).apply()
        entries = lib.all.toMap()
    }
    var slot by remember { mutableStateOf(vm.activeSlot) }
    fun select(s: String) {
        if (slot == s) return
        val now = vm.exportPreset()
        vm.comparison[slot] = now
        vm.applyPreset(vm.comparison[s] ?: now)
        slot = s
        vm.activeSlot = s
    }
    Strip {
        for (s in listOf("A", "B")) {
            Key(s, s == slot) { select(s) }
        }
        val other = if (slot == "A") "B" else "A"
        Key("$slot → $other") { vm.comparison[other] = vm.exportPreset() }
        Box(
            Modifier.background(
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.shapes.small,
                )
                .pointerInput(slot) {
                    detectTapGestures(
                        onPress = {
                            val preview = vm.comparison[other] ?: return@detectTapGestures
                            if (kotlinx.coroutines.withTimeoutOrNull(300) { tryAwaitRelease() } == null) {
                                vm.startPreview(preview)
                                try { tryAwaitRelease() } finally { vm.endPreview() }
                            }
                        }
                    )
                }
                .padding(9.dp)
        ) {
            Text(stringResource(R.string.studio_compare))
        }
    }
    Strip {
        Key(stringResource(R.string.studio_undo)) { vm.undo(false) }
        Key(stringResource(R.string.studio_redo)) { vm.undo(true) }
    }
    OutlinedTextField(name, { name = it.trimStart() }, label = { Text(stringResource(R.string.studio_name)) }, singleLine = true)
    Key(if (name in entries) stringResource(R.string.studio_overwrite) else stringResource(R.string.studio_save), true, name.isNotBlank()) {
        save(name, vm.exportPreset(name))
    }
    entries.keys.sortedWith(compareBy<String> { it !in fav }.thenBy { it }).forEach { k ->
        val p = remember(entries[k]) {
            runCatching { FilterPreset.fromJsonString(entries[k] as String) }.getOrNull()
        }
        Text(k, style = MaterialTheme.typography.titleMedium)
        Strip {
            Key(if (k in fav) "★" else "☆") {
                fav = if (k in fav) fav - k else fav + k
                vm.routes.prefs.edit().putStringSet("favorites", fav).apply()
            }
            if (p != null) {
                Key(stringResource(R.string.studio_apply)) {
                    vm.applyPreset(p)
                    name = k
                }
                Key(stringResource(R.string.studio_copy)) {
                    var copy = "$k $suffix"
                    while (copy in entries) copy += " 2"
                    save(copy, p)
                }
                Key(stringResource(R.string.studio_rename), false, name.isNotBlank() && name !in entries) {
                    lib.edit().putString(name, p.copy(name=name).toJsonString(false)).remove(k).apply()
                    if (k in fav) {
                        fav = fav - k + name
                        vm.routes.prefs.edit().putStringSet("favorites",fav).apply()
                    }
                    entries = lib.all.toMap()
                }
            } else Text(stringResource(R.string.studio_unreadable))
            Key(stringResource(R.string.studio_delete)) {
                fav = fav - k
                vm.routes.prefs.edit().putStringSet("favorites",fav).apply()
                lib.edit().remove(k).apply()
                entries = lib.all.toMap()
            }
        }
    }
}

@Composable
private fun Response(vm: AudioEngineViewModel) {
    val p = vm.exportPreset()
    val rate = vm.currentRate
    val sections = remember(p, rate) { p.sections(rate) }
    var gain by remember { mutableStateOf(true) }
    var refs by remember { mutableStateOf(true) }
    var cursor by remember { mutableFloatStateOf(.5f) }
    val top = min(20000.0, rate * .49)
    fun freq(x: Float) = 20 * (top / 20).pow(x.toDouble())
    fun total(x: Float) =
        sections.sumOf { it.db(freq(x), rate) } +
            if (gain) 20 * log10(p.filterGain.toDouble()) else 0.0
    val curves =
        remember(p, rate, gain) {
            List(4) { k ->
                List(321) { i ->
                    if (k == 3) total(i / 320f) else sections[k].db(freq(i / 320f), rate)
                }
            }
        }
    val limit = max(12.0, ceil(curves.flatten().maxOf { abs(it) } / 12) * 12)
    val colors =
        listOf(
            Color(0xff4086dc),
            Color(0xffcc9032),
            Color(0xff2bb59f),
            MaterialTheme.colorScheme.primary,
        )
    Text(stringResource(R.string.studio_total, limit.toInt()), style = MaterialTheme.typography.titleMedium)
    Text("%.1f Hz     %+.2f dB".format(freq(cursor), total(cursor)))
    Canvas(
        Modifier.fillMaxWidth()
            .height(210.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { cursor = (it.x / size.width).coerceIn(0f, 1f) }
                ) { change, _ ->
                    cursor = (change.position.x / size.width).coerceIn(0f, 1f)
                }
            }
    ) {
        val mid = size.height / 2
        drawLine(Color.Gray, Offset(0f, mid), Offset(size.width, mid))
        curves.forEachIndexed { k, values ->
            if (k == 3 || refs) {
                val path = Path()
                values.forEachIndexed { i, v ->
                    val y = mid * (1 - (v / limit).toFloat())
                    if (i == 0) path.moveTo(0f, y) else path.lineTo(size.width * i / 320, y)
                }
                drawPath(path, colors[k], style = Stroke(if (k == 3) 5f else 2f))
            }
        }
        drawLine(
            Color.Gray,
            Offset(size.width * cursor, 0f),
            Offset(size.width * cursor, size.height),
        )
    }
    Text(stringResource(R.string.studio_measure, top.toInt()))
    Option(stringResource(R.string.studio_gain), gain) { gain = it }
    Option(stringResource(R.string.studio_refs), refs) { refs = it }
    if (refs)
        listOf(stringResource(R.string.studio_forward), stringResource(R.string.studio_inverse), "EQ").forEachIndexed { i, label ->
            Text("$label   %+.2f dB".format(sections[i].db(freq(cursor), rate)), color = colors[i])
        }
}

@Composable
internal fun TakeDetails(vm: AudioEngineViewModel, clip: RecordedClip) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val export = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument(clip.mimeType)
    ) { target ->
        if (target != null) scope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val resolver = context.contentResolver
                    check(target.toString() != clip.fileURL)
                    val input = if (clip.fileURL.startsWith("content:"))
                        resolver.openInputStream(android.net.Uri.parse(clip.fileURL))
                    else java.io.File(clip.fileURL).inputStream()
                    requireNotNull(input).use { source ->
                        requireNotNull(resolver.openOutputStream(target)).use { source.copyTo(it) }
                    }
                }
            }
            android.widget.Toast.makeText(context,
                if(result.isSuccess) context.getString(R.string.studio_export_ok) else context.getString(R.string.studio_export_error),
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Key(stringResource(R.string.studio_export)) { export.launch(clip.fileName.replace('/', '_')) }
    val info =
        remember(clip.id) { runCatching { org.json.JSONObject(clip.details) }.getOrNull() }
            ?: return
    val markers = info.optJSONArray("markers") ?: org.json.JSONArray()
    val events = info.optJSONArray("events") ?: org.json.JSONArray()
    Text(
        info.optString("device") + " · " + info.optString("format"),
        style = MaterialTheme.typography.bodySmall,
    )
    val playing by vm.playingId.collectAsState()
    if (markers.length() > 0) {
        Text(stringResource(R.string.studio_jump), style = MaterialTheme.typography.labelMedium)
        Strip {
            repeat(markers.length()) { i ->
                val ms = markers.getLong(i)
                Key("%.2fs".format(ms / 1000.0), false, playing == clip.id) {
                    vm.seekPlaybackTo(ms)
                }
            }
        }
    }
    if (events.length() > 0) {
        var index by remember { mutableIntStateOf(0) }
        val event = events.getJSONObject(index)
        Text(stringResource(R.string.studio_snapshot,index+1,events.length(),event.getLong("ms") / 1000.0))
        if (events.length() > 1)
            Slider(
                index.toFloat(),
                { index = it.roundToInt() },
                valueRange = 0f..(events.length() - 1).toFloat(),
            )
        Key(stringResource(R.string.studio_restore)) {
            vm.applyPreset(FilterPreset.fromJsonString(event.getJSONObject("preset").toString()))
        }
    }
}
