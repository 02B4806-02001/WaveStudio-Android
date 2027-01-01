package org.mhrri.wavestudio

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
    val color = if (on) studioAccent else studioFill
    Surface(onClick = click, enabled = enabled, shape = RoundedCornerShape(10.dp), color = color) {
        Text(
            label,
            Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.SansSerif,
            color = if (on) Color.White else if (enabled) Color.Unspecified else MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
private fun Option(label: String, value: Boolean, change: (Boolean) -> Unit) {
    StudioGroup { FormSwitch(label, value, change = change) }
}

private fun db(x: Float) = if (x <= 0) "−∞" else "%.1f".format(20 * log10(x))

@Composable
internal fun LevelStrip(
    m: Meter, input: Boolean = true, hz: Float? = null, meters: Boolean = true,
    frequency: Boolean = true, clear: () -> Unit
) {
    if (!meters && !frequency) return
    val fg = MaterialTheme.colorScheme.onSurfaceVariant
    val alert = MaterialTheme.colorScheme.error
    Row(
        Modifier.fillMaxWidth().clickable(onClick = clear).padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (meters) {
            val track = fg.copy(alpha = .12f)
            Canvas(Modifier.weight(1f).height(4.dp).clip(CircleShape).testTag("level-track")) {
                fun position(v: Float) = size.width * (1 + 20 * log10(max(v, .000001f)) / 72).coerceIn(0f, 1f)
                drawRect(track)
                val ramp = Brush.horizontalGradient(
                    0f to Color(0xFF29CDB6), .62f to Color(0xFF34C759),
                    .86f to Color(0xFFFFCC00), 1f to Color(0xFFFF3B30), endX = size.width
                )
                drawRect(ramp, size = Size(position(m.peak), size.height))
                val w = min(1.dp.toPx(), size.width)
                if (m.hold > 0) drawRect(if (m.hold >= 1) alert else fg,
                    Offset((position(m.hold) - w/2).coerceIn(0f, size.width-w), 0f), Size(w, size.height))
            }
            val reading = if (m.peak > 0f) "R ${db(m.rms)}  P ${db(m.peak)}" else "R —  P —"
            Readout(reading, Modifier.semantics { contentDescription = "RMS ${db(m.rms)} dBFS, Peak ${db(m.peak)} dBFS" })
            if (m.clips > 0) Readout((if (input) "CLIP " else "OVER ") + m.clips, color = alert)
        } else Spacer(Modifier.weight(1f))
        if (frequency) {
            val value = hz?.takeIf { it.isFinite() && it > 0f }
            Readout(if (input) value?.let { "%.2f Hz".format(it) } ?: "— Hz"
                else value?.let { "%.2f ms".format(1000 / it) } ?: "— ms")
        }
    }
}

@Composable
private fun Readout(text: String, modifier: Modifier = Modifier,
                    color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, modifier, color = color, style = MaterialTheme.typography.bodySmall.copy(
        fontFeatureSettings = "tnum", letterSpacing = 0.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun DeviceCaption(vm: AudioEngineViewModel, input: Boolean, open: () -> Unit) {
    val device by (if (input) vm.routes.input else vm.routes.output).collectAsState()
    val imported by vm.useImportedSignal.collectAsState()
    val test by vm.useTestSignal.collectAsState()
    val display = when {
        input && imported -> stringResource(R.string.studio_imported).substringAfter(" · ") + " · ${vm.currentRate/1000f}k"
        input && test -> stringResource(R.string.test_mode_label)
        else -> deviceLabel(device).replace(" Hz","Hz")
    }
    Readout(display, Modifier.widthIn(max = 110.dp).clickable(onClick = open).padding(vertical = 6.dp))
}

@Composable
internal fun RateMenu(vm: AudioEngineViewModel) {
    val rate by vm.publishRateOption.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.clickable { expanded = true }.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            StudioNumber("${rate.hz} Hz")
            Icon(Icons.Default.UnfoldMore, null, Modifier.size(16.dp), tint = studioAccent)
        }
        DropdownMenu(expanded, { expanded = false }) {
            AudioEngineViewModel.PublishRateOption.entries.forEach { r ->
                DropdownMenuItem(text = { Text("${r.hz} Hz") }, trailingIcon = {
                    if (rate == r) Icon(Icons.Default.Check, null)
                }, onClick = { vm.setPublishRateOption(r); expanded = false })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StudioPanels(vm: AudioEngineViewModel, ui: StudioUi) {
    val context = LocalContext.current
    val ask by vm.routes.ask.collectAsState()
    if (ask) {
        AlertDialog(
            onDismissRequest = { vm.routes.ask.value = false },
            title = { Text(stringResource(R.string.studio_missing)) },
            text = { Text(stringResource(R.string.studio_retry)) },
            confirmButton = {
                TextButton({
                    vm.routes.ask.value = false
                    vm.startEngine(context, true)
                }) { Text(stringResource(R.string.studio_local)) }
            },
            dismissButton = {
                TextButton({
                    vm.routes.ask.value = false
                    ui.page = StudioPage.Devices
                }) { Text(stringResource(R.string.studio_choose)) }
            }
        )
    }
    val page = ui.page ?: return
    val background = if (studioDark) Color(0xff101011) else Color(0xfff2f2f7)
    val ink = if (studioDark) Color.White else Color(0xff171719)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = MaterialTheme.colorScheme.copy(
        primary = studioAccent, onPrimary = Color.White, surface = studioGroup, onSurface = ink,
        surfaceContainerHighest = studioFill, onSurfaceVariant = studioSecondary
    )
    MaterialTheme(colorScheme = colors, typography = Typography()) {
        ModalBottomSheet(
            onDismissRequest = { ui.page = null },
            sheetState = sheet,
            containerColor = background,
            contentColor = ink,
            scrimColor = Color.Black.copy(alpha = .28f),
            dragHandle = null,
            shape = RoundedCornerShape(topStart = 25.dp, topEnd = 25.dp)
        ) {
            val height = if (page == StudioPage.Scope) .84f else .78f
            Column(Modifier.fillMaxWidth().heightIn(max =
                androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * height)) {
                Box(Modifier.fillMaxWidth().padding(top = 7.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(38.dp, 4.dp).background(ink.copy(alpha = .21f), CircleShape))
                }
                Box(Modifier.fillMaxWidth().heightIn(min = 49.dp).padding(horizontal = 12.dp)) {
                    Text(stringResource(page.title),
                        Modifier.align(Alignment.Center).padding(horizontal = 56.dp),
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { ui.page = null }, modifier = Modifier.align(Alignment.CenterEnd)) {
                        Text(stringResource(R.string.studio_done), fontSize = 16.sp)
                    }
                }
                Column(
                    Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (page) {
                        StudioPage.Scope -> ScopeOptionsForm(vm)
                        StudioPage.Devices -> Devices(vm)
                        StudioPage.Takes -> Takes(vm, ui)
                        StudioPage.Profiles -> Profiles(vm)
                        StudioPage.Response -> Response(vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun deviceLabel(value: String): String {
        val context = LocalContext.current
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
    val monitoring by vm.isMonitoring.collectAsState()
    GroupTitle(stringResource(R.string.studio_route_status))
    StudioGroup {
        val source = if (imported) stringResource(R.string.studio_imported)
            else stringResource(R.string.studio_input, deviceLabel(input))
        val sink = if (monitoring) deviceLabel(output) else stringResource(R.string.studio_off_monitor)
        Text(source, Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
        StudioSeparator()
        Text(stringResource(R.string.studio_output) + " " + sink,
            Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
    }
    Text(stringResource(R.string.studio_next), Modifier.padding(horizontal = 12.dp),
        style = MaterialTheme.typography.bodySmall, color = studioSecondary)
    for (mic in listOf(true, false)) {
        var selected by remember(mic) { mutableStateOf(r.preferred(mic)) }
        GroupTitle(stringResource(if (mic) R.string.studio_in else R.string.studio_out))
        val devices = remember(mic,revision) { r.devices(mic).map(r::key).distinct() }
        StudioGroup {
            (listOf("") + devices).forEachIndexed { index, name ->
                if (index != 0) StudioSeparator()
                ChoiceLine(deviceLabel(name).ifEmpty { stringResource(R.string.studio_auto) }, name == selected) {
                    selected = name
                    r.prefs.edit().putString(if (mic) "in" else "out", name).apply()
                }
            }
            if (selected.isNotEmpty() && selected !in devices)
                Text(stringResource(R.string.studio_disconnected, deviceLabel(selected)),
                    Modifier.padding(bottom = 10.dp), color = MaterialTheme.colorScheme.error)
        }
    }
    var lock by remember { mutableStateOf(r.prefs.getBoolean("lock", true)) }
    var missing by remember { mutableIntStateOf(r.prefs.getInt("missing", 2)) }
    GroupTitle(stringResource(R.string.studio_protection))
    StudioGroup {
        FormSwitch(stringResource(R.string.studio_lock), lock) {
            lock = it
            r.prefs.edit().putBoolean("lock", it).apply()
        }
        StudioSeparator()
        val choices = listOf(R.string.studio_block, R.string.studio_local_warn,
            R.string.studio_ask, R.string.studio_local_silent)
        var open by remember { mutableStateOf(false) }
        Box {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = true },
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.studio_policy), Modifier.weight(1f), fontSize = 15.sp)
                Text(stringResource(choices[missing]), Modifier.widthIn(max = 150.dp),
                    color = studioSecondary, fontSize = 14.sp)
                Icon(Icons.Default.UnfoldMore, null, Modifier.size(18.dp), tint = studioSecondary)
            }
            DropdownMenu(open, { open = false }) {
                choices.forEachIndexed { i, res ->
                    DropdownMenuItem(text = { Text(stringResource(res)) },
                        trailingIcon = { if(i == missing) Icon(Icons.Default.Check, null) },
                        onClick = {
                            missing = i
                            r.prefs.edit().putInt("missing", i).apply()
                            open = false
                        })
                }
            }
        }
    }
}

@Composable
private fun ChoiceLine(title: String, checked: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 45.dp).semantics { selected = checked }
        .clickable(onClick = choose), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 16.sp)
        if (checked) Icon(Icons.Default.Check, null, Modifier.size(21.dp), tint = studioAccent)
    }
}

@Composable
private fun Takes(vm: AudioEngineViewModel, ui: StudioUi) {
    val ctx = LocalContext.current
    val rec by vm.isRecording.collectAsState()
    val running by vm.isRunning.collectAsState()
    val c by vm.options.collectAsState()
    val fmt by vm.recordingFormat.collectAsState()
    val rate by vm.recordingSampleRate.collectAsState()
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
    GroupTitle(stringResource(R.string.studio_format))
    StudioGroup {
        AudioEngineViewModel.RecordingFormat.entries.forEachIndexed { i, v ->
            if (i != 0) StudioSeparator()
            val label = if (v.usesMuxer) v.label else "WAV 16-bit PCM"
            Row(Modifier.fillMaxWidth().heightIn(min = 43.dp)
                .clickable(enabled = !rec && !saving) { vm.setRecordingFormat(v) },
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f))
                if (v == fmt) Icon(Icons.Default.Check, null, Modifier.size(20.dp), tint = studioAccent)
            }
        }
    }
    Text(stringResource(R.string.studio_space, bps * 180 / 1e6, free?.toString() ?: "—"),
        Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall, color = studioSecondary)
    if (fmt.usesMuxer) Text(stringResource(R.string.studio_backup),
        Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall, color = studioSecondary)
    GroupTitle(stringResource(R.string.studio_history))
    StudioGroup {
        val times = listOf(0, 5, 10, 20, 30)
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)
            .background(studioFill, RoundedCornerShape(9.dp)).padding(3.dp)) {
            times.forEach { seconds ->
                val current = c.seconds == seconds
                Box(Modifier.weight(1f).height(31.dp)
                    .background(if (current) studioGroup else Color.Transparent, RoundedCornerShape(7.dp))
                    .semantics { selected = current }
                    .clickable(enabled = !running && !saving) {
                        vm.configure(c.copy(seconds = seconds, lead = min(c.lead, seconds)))
                    }, contentAlignment = Alignment.Center) {
                    Text(if (seconds == 0) stringResource(R.string.studio_off) else "$seconds s",
                        fontSize = 13.sp, color = if (current) MaterialTheme.colorScheme.onSurface else studioSecondary)
                }
            }
        }
        StudioSeparator()
        FormSwitch(stringResource(R.string.studio_interval_mode), ui.interval, !rec && !saving) {
            ui.useIntervals(it)
        }
        if (ui.interval && c.seconds > 0) {
            StudioSeparator()
            SettingSlider(stringResource(R.string.studio_interval_lead), "${c.lead} s",
                c.lead.toFloat(), 0f..c.seconds.toFloat()) {
                vm.configure(c.copy(lead = it.roundToInt()))
            }
        }
    }
    Text(stringResource(R.string.studio_record_hint), Modifier.padding(horizontal = 12.dp),
        style = MaterialTheme.typography.bodySmall, color = studioSecondary)
}

@Composable
internal fun ComparisonRow(vm: AudioEngineViewModel) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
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
                                run {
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
    }
}

@Composable
private fun Profiles(vm: AudioEngineViewModel) {
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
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
    OutlinedTextField(name, { name = it.trimStart() }, label = { Text(stringResource(R.string.studio_name)) }, singleLine = true)
    Key(if (name in entries) stringResource(R.string.studio_overwrite) else stringResource(R.string.studio_save), true, name.isNotBlank()) {
        focus.clearFocus()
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
