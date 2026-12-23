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
    private var headphoneId: Int? = null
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

    fun attach(t: AudioTrack) {
        sink = t
        headphoneId = null
        val preferred = selected(false)
        preferred?.let { t.preferredDevice = it }
        t.addOnRoutingChangedListener(
            AudioRouting.OnRoutingChangedListener { checkOutput(t) },
            main,
        )
        main.postDelayed(
            {
                if (
                    sink === t &&
                        t.playState == AudioTrack.PLAYSTATE_PLAYING &&
                        preferred != null &&
                        t.routedDevice?.id != preferred.id
                )
                    lost(false)
                else checkOutput(t)
            },
            150,
        )
    }

    private fun checkOutput(t: AudioTrack) {
        if (sink !== t || t.playState != AudioTrack.PLAYSTATE_PLAYING) return
        val d = t.routedDevice
        output.value = d?.let(::key) ?: "路由待确认"
        if (headphoneId != null && d?.id != headphoneId) {
            headphoneId = null
            lost(false)
        } else if (d != null && d.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) headphoneId = d.id
    }

    fun stopped() {
        source = null
        sink = null
        input.value = "未采集"
        output.value = "未监听"
    }
}
