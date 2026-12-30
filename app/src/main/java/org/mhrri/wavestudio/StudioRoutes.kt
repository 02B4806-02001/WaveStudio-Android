package org.mhrri.wavestudio

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow

internal class StudioRoutes(context: Context, val lost: (Boolean) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    val prefs = context.getSharedPreferences("studio_devices", 0)
    val input = MutableStateFlow("未采集")
    val output = MutableStateFlow("未监听")
    val ask = MutableStateFlow(false)
    private val main = Handler(Looper.getMainLooper())
    private var lockedId: Int? = null
    private var expectedOutput: Int? = null
    @Volatile private var confirmed: AudioTrack? = null

    fun watchDevices(refresh: () -> Unit): () -> Unit {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
        }
        manager.registerAudioDeviceCallback(callback, main)
        return { manager.unregisterAudioDeviceCallback(callback) }
    }
    private var source: AudioRecord? = null
    @Volatile private var sink: AudioTrack? = null

    fun devices(mic: Boolean) =
        manager.getDevices(
            if (mic) AudioManager.GET_DEVICES_INPUTS else AudioManager.GET_DEVICES_OUTPUTS
        )

    fun key(d: AudioDeviceInfo): String {
        val label =
            when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> "本机麦克风"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙立体声"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
                else -> "设备 ${d.type}"
            }
        return "$label · ${d.productName}"
    }

    fun preferred(mic: Boolean) = prefs.getString(if (mic) "in" else "out", "").orEmpty()

    fun external(d: AudioDeviceInfo) =
        d.type in
            listOf(
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
            )

    fun selected(mic: Boolean): AudioDeviceInfo? {
        val list = devices(mic)
        val name = preferred(mic)
        return if (name.isEmpty())
            list.firstOrNull {
                if (mic) external(it) else it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        else list.firstOrNull { key(it) == name }
    }

    fun attach(r: AudioRecord, d: AudioDeviceInfo?) {
        source = r
        lockedId = null
        if (d != null) r.preferredDevice = d
        r.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { checkInput(r) }, main)
    }

    fun checkInput(r: AudioRecord) {
        if (source !== r) return
        val d = r.routedDevice
        input.value = (d?.let(::key) ?: "路由待确认") + " · ${r.sampleRate} Hz"
        if (lockedId != null && d?.id != lockedId && prefs.getBoolean("lock", true)) {
            lockedId = null
            lost(true)
            return
        }
        if (d != null && external(d)) lockedId = d.id
    }

    @Synchronized
    fun attach(t: AudioTrack) {
        val preferred = selected(false)
        check(preferred != null || preferred(false).isEmpty()) { "首选监听设备已断开" }
        check(t.setVolume(0f) == AudioTrack.SUCCESS)
        if (preferred != null) check(t.setPreferredDevice(preferred)) { "无法选择监听设备" }
        expectedOutput = preferred?.id
        confirmed = null
        sink = t
        output.value = "路由待确认"
        t.addOnRoutingChangedListener(
            AudioRouting.OnRoutingChangedListener { checkOutput(t, false) }, main
        )
        t.play()
        main.post { checkOutput(t, false) }
        main.postDelayed({ checkOutput(t, true) }, 1000)
    }

    fun canPlay(t: AudioTrack) = confirmed === t

    @Synchronized
    private fun checkOutput(t: AudioTrack, timeout: Boolean) {
        if (sink !== t) return
        val d = t.routedDevice
        if (d != null && (expectedOutput == null || d.id == expectedOutput) &&
            t.playState == AudioTrack.PLAYSTATE_PLAYING && t.setVolume(1f) == AudioTrack.SUCCESS) {
            expectedOutput = d.id
            output.value = key(d)
            confirmed = t
        } else if (timeout || confirmed === t) {
            confirmed = null
            t.setVolume(0f)
            runCatching { t.pause(); t.flush() }
            sink = null
            lost(false)
        }
    }

    @Synchronized
    fun detach(t: AudioTrack) {
        if (sink === t) {
            confirmed = null
            sink = null
            output.value = "未监听"
        }
    }

    fun stopped() {
        source = null
        sink = null
        confirmed = null
        input.value = "未采集"
        output.value = "未监听"
    }
}
