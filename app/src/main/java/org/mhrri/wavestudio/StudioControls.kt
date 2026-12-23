package org.mhrri.wavestudio

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
    Column(Modifier.width(90.dp).clickable(onClick = clear)) {
        Text(
            db(m.peak) + " dBFS" + if (m.clips > 0) " !" else "",
            style = MaterialTheme.typography.labelSmall,
            color = if (m.clips > 0) alert else normal,
        )
        Canvas(Modifier.fillMaxWidth().height(5.dp)) {
            fun x(v: Float) = size.width * (1 + 20 * log10(max(v, .0001f)) / 60).coerceIn(0f, 1f)
            drawRect(normal.copy(alpha = .12f))
            drawLine(normal.copy(alpha = .4f), Offset.Zero, Offset(x(m.peak), 0f), size.height * 2)
            drawLine(normal, Offset.Zero, Offset(x(m.rms), 0f), size.height * 2)
            drawLine(
                if (m.hold >= 1) alert else normal,
                Offset(x(m.hold), 0f),
                Offset(x(m.hold), size.height),
                4f,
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
    Strip {
        Key("工具", page >= 0) { page = 0 }
        if (rec) Key("打点 $count", true) { vm.mark() }
        Key(if (paused) "继续" else "暂停", paused, running && !test && c.seconds > 0) {
            vm.freeze()
            scrub = !paused
        }
        if (paused) Key("回看") { scrub = true }
        Key("TRG", trigger) { toggle() }
        Key(if (c.timebase) "%.1f 周期".format(c.cycles) else "自动时基", c.timebase) {
            vm.configure(c.copy(timebase = !c.timebase))
        }
        if (c.frequency)
            Text(
                f.hz?.let { "%.2f Hz · %.2f ms".format(it, 1000 / it) } ?: "— Hz",
                style = MaterialTheme.typography.labelMedium,
            )
        Key("区间") { page = 2 }
        Key("设备") { page = 1 }
    }
    if (scrub && paused)
        androidx.compose.ui.window.Popup(
            alignment = Alignment.TopCenter,
            offset = androidx.compose.ui.unit.IntOffset(0, -220),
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
            title = { Text("未连接首选拾音器") },
            text = { Text("可以连接拾音器后重试，或仅本次使用本机麦克风。") },
            confirmButton = {
                TextButton({
                    vm.routes.ask.value = false
                    vm.startEngine(context, true)
                }) {
                    Text("使用本机")
                }
            },
            dismissButton = {
                TextButton({
                    vm.routes.ask.value = false
                    page = 1
                }) {
                    Text("选择设备")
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
                        listOf("波形", "设备", "录音", "预设", "频响").forEachIndexed { i, s ->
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
                                    Text("刷新率 · ${fps.hz} Hz")
                                    Strip {
                                        AudioEngineViewModel.PublishRateOption.entries.forEach { r
                                            ->
                                            Key(r.hz.toString(), fps == r) {
                                                vm.setPublishRateOption(r)
                                            }
                                        }
                                    }
                                    Option("同步触发 · OUTPUT", trigger) { toggle() }
                                    Option("显示频率和周期", c.frequency) {
                                        vm.configure(c.copy(frequency = it))
                                    }
                                    Option("自动时基 · %.2f ms".format(f.span), c.timebase) {
                                        vm.configure(c.copy(timebase = it))
                                    }
                                    if (c.timebase)
                                        Adjust("目标 %.1f 周期".format(c.cycles), c.cycles, .5f..3f) {
                                            vm.configure(c.copy(cycles = round(it * 10) / 10))
                                        }
                                    Option("电平表", c.meters) { vm.configure(c.copy(meters = it)) }
                                    if (c.meters) {
                                        listOf("IN" to f.inputLevel, "OUT" to f.outputLevel)
                                            .forEach { (name, m) ->
                                                Text(
                                                    "$name  RMS ${db(m.rms)} · 保持 ${db(m.hold)} dBFS · ${m.clips} 样本触顶",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        Key("清除峰值及计数") { vm.clearPeaks() }
                                    }
                                    Option("输入自动缩放", c.autoIn) { vm.configure(c.copy(autoIn = it)) }
                                    Option("输出自动缩放", c.autoOut) {
                                        vm.configure(c.copy(autoOut = it))
                                    }
                                    if (c.autoIn || c.autoOut) {
                                        Adjust(
                                            "目标高度 ${(100*c.height).roundToInt()}%",
                                            c.height,
                                            0.3f..0.98f,
                                        ) {
                                            vm.configure(c.copy(height = it))
                                        }
                                        Adjust("响应 %.2f s".format(c.speed), c.speed, .05f..2f) {
                                            vm.configure(c.copy(speed = it))
                                        }
                                        Adjust("底噪 ${c.floor.toInt()} dBFS", c.floor, -96f..-20f) {
                                            vm.configure(c.copy(floor = it))
                                        }
                                        Adjust("最大 ${c.ceiling.toInt()}×", c.ceiling, 1f..100f) {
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
                    TextButton({ page = -1 }, Modifier.align(Alignment.End)) { Text("完成") }
                }
            }
        }
}

@Composable
private fun Devices(vm: AudioEngineViewModel) {
    val r = vm.routes
    val input by r.input.collectAsState()
    val output by r.output.collectAsState()
    val monitoring by vm.isMonitoring.collectAsState()
    Text("实际输入 · $input")
    Text("实际输出 · " + if (monitoring) output else "未监听")
    Text("首选设备在下次开启采集或监听时生效", style = MaterialTheme.typography.bodySmall)
    for (mic in listOf(true, false)) {
        var selected by remember(mic) { mutableStateOf(r.preferred(mic)) }
        Text(if (mic) "输入设备" else "输出设备", style = MaterialTheme.typography.titleMedium)
        (listOf("") + r.devices(mic).map(r::key)).distinct().forEach { name ->
            Key((if (name == selected) "✓ " else "") + name.ifEmpty { "自动" }, name == selected) {
                selected = name
                r.prefs.edit().putString(if (mic) "in" else "out", name).apply()
            }
        }
    }
    var lock by remember { mutableStateOf(r.prefs.getBoolean("lock", true)) }
    Option("锁定外置输入，断开时停止采集", lock) {
        lock = it
        r.prefs.edit().putBoolean("lock", it).apply()
    }
    Text("缺少拾音器时")
    var missing by remember { mutableIntStateOf(r.prefs.getInt("missing", 2)) }
    listOf("禁止采集", "使用本机并提醒", "询问我", "使用本机（不弹窗）").forEachIndexed { i, s ->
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
    val free = remember { (ctx.getExternalFilesDir(null) ?: ctx.filesDir).usableSpace }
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
        "每 3 分钟约 %.2f MB · 本机剩余约 %d 分钟"
            .format(
                bps * 180 / 1e6,
                free / (bps + if (fmt.usesMuxer) min(rate, vm.currentRate) * 2 else 0) / 60,
            )
    )
    if (fmt.usesMuxer)
        Text("录制时额外保留临时 PCM，正常封装后删除。剩余时长已计入临时空间。", style = MaterialTheme.typography.bodySmall)
    Text("历史缓存 · 停止采集后可调整")
    Strip {
        listOf(0, 5, 10, 20, 30).forEach { s ->
            Key(if (s == 0) "关" else "$s s", s == c.seconds, !running) {
                vm.configure(c.copy(seconds = s, lead = min(c.lead, s)))
            }
        }
    }
    if (c.seconds > 0)
        Adjust("区间起步回溯 ${c.lead} 秒", c.lead.toFloat(), 0f..c.seconds.toFloat()) {
            vm.configure(c.copy(lead = it.roundToInt()))
        }
    Text("普通录音不会补录。结束区间后仍保持采集与监听。")
    if (rec) {
        Text("● REC  %.2f s".format(ms / 1000.0))
        Strip {
            Key("打点 $n") { vm.mark() }
            Key("结束区间") {
                vm.stopRecording()
                close()
            }
        }
    } else {
        Strip {
            Key("开始区间", true, running) {
                vm.startRecording(ctx, c.lead)
                close()
            }
            if (c.seconds > 0)
                Key("回溯 ${c.seconds} 秒并录音", false, running) {
                    vm.startRecording(ctx, c.seconds)
                    close()
                }
        }
    }
}

@Composable
private fun Profiles(vm: AudioEngineViewModel) {
    val lib = vm.library
    var list by remember { mutableStateOf(lib.all.keys.toList()) }
    var name by remember { mutableStateOf("") }
    var fav by remember {
        mutableStateOf(vm.routes.prefs.getStringSet("favorites", emptySet()).orEmpty())
    }
    fun save(key: String, p: FilterPreset) {
        lib.edit().putString(key, p.copy(name = key).toJsonString(false)).apply()
        list = lib.all.keys.toList()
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
                            val old = vm.exportPreset()
                            try {
                                kotlinx.coroutines.withTimeoutOrNull(300) { tryAwaitRelease() }
                                    ?: run {
                                        vm.comparison[other]?.let { vm.applyPreset(it) }
                                        tryAwaitRelease()
                                    }
                            } finally {
                                vm.applyPreset(old)
                            }
                        }
                    )
                }
                .padding(9.dp)
        ) {
            Text("按住对比")
        }
    }
    Strip {
        Key("撤销") { vm.undo(false) }
        Key("重做") { vm.undo(true) }
    }
    OutlinedTextField(name, { name = it.trimStart() }, label = { Text("预设名称") }, singleLine = true)
    Key(if (name in list) "覆盖当前同名预设" else "保存当前参数", true, name.isNotBlank()) {
        save(name, vm.exportPreset(name))
    }
    list.sortedWith(compareBy<String> { it !in fav }.thenBy { it }).forEach { k ->
        val p =
            remember(k, lib.getString(k, null)) {
                FilterPreset.fromJsonString(lib.getString(k, "")!!)
            }
        Text(k, style = MaterialTheme.typography.titleMedium)
        Strip {
            Key(if (k in fav) "★" else "☆") {
                fav = if (k in fav) fav - k else fav + k
                vm.routes.prefs.edit().putStringSet("favorites", fav).apply()
            }
            Key("应用") {
                vm.applyPreset(p)
                name = k
            }
            Key("复制") {
                var copy = "$k 副本"
                while (copy in list) copy += " 2"
                save(copy, p)
            }
            Key("改为上方名称", false, name.isNotBlank() && name !in list) {
                save(name, p)
                lib.edit().remove(k).apply()
                list = lib.all.keys.toList()
            }
            Key("删除") {
                lib.edit().remove(k).apply()
                list = lib.all.keys.toList()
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
    Text("综合线性响应 · ±${limit.toInt()} dB", style = MaterialTheme.typography.titleMedium)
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
    Text("20 Hz  ·  长按拖动测量  ·  ${top.toInt()} Hz")
    Option("计入总增益", gain) { gain = it }
    Option("参考曲线 · 正向 / 反向 / EQ", refs) { refs = it }
    if (refs)
        listOf("正向含全局高通", "反向", "EQ").forEachIndexed { i, label ->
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
                if(result.isSuccess) "已导出录音" else "导出失败，请检查目标目录",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Key("导出音频副本") { export.launch(clip.fileName.replace('/', '_')) }
    val info =
        remember(clip.id) { runCatching { org.json.JSONObject(clip.details) }.getOrNull() }
            ?: return
    val markers = info.optJSONArray("markers") ?: return
    val events = info.optJSONArray("events") ?: return
    Text(
        info.optString("device") + " · " + info.optString("format"),
        style = MaterialTheme.typography.bodySmall,
    )
    val playing by vm.playingId.collectAsState()
    if (markers.length() > 0) {
        Text("播放时可跳转到标记", style = MaterialTheme.typography.labelMedium)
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
        Text("参数快照 ${index+1}/${events.length()} · %.2fs".format(event.getLong("ms") / 1000.0))
        if (events.length() > 1)
            Slider(
                index.toFloat(),
                { index = it.roundToInt() },
                valueRange = 0f..(events.length() - 1).toFloat(),
            )
        Key("恢复该时刻参数") {
            vm.applyPreset(FilterPreset.fromJsonString(event.getJSONObject("preset").toString()))
        }
    }
}
