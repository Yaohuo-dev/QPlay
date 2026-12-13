package com.andrerinas.openheadunit.main

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.carlife.CarLifeManager
import com.andrerinas.openheadunit.utils.Settings
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.qplay.hicar.AppSettings
import com.qplay.hicar.BluetoothAddressPolicy
import com.qplay.hicar.WirelessPreferences

/**
 * 2026-12-05 用户要求：设置拆成「通用设置」+「模式设置」。
 * 模式专属项（HiCar / CarLink / CarPlay）各归各名下：本页按 mode 参数只显示对应区块。
 *
 * mode: "hicar" | "carlink" | "carplay"
 */
class ModeSettingsFragment : Fragment(R.layout.fragment_mode_settings) {

    private var mode = "carlink"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = arguments?.getString(ARG_MODE).takeIf { it in MODES } ?: "carlink"
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = when (mode) {
                "hicar" -> getString(R.string.mode_settings_hicar)
                "carplay" -> getString(R.string.mode_settings_carplay)
                else -> getString(R.string.mode_settings_carlink)
            }
            setNavigationOnClickListener { requireActivity().finish() }
        }
        view.findViewById<View>(R.id.section_hicar).isVisible = mode == "hicar"
        view.findViewById<View>(R.id.section_carlink).isVisible = mode == "carlink"
        view.findViewById<View>(R.id.section_carplay).isVisible = mode == "carplay"

        when (mode) {
            "hicar" -> bindHiCarSettings(view)
            "carlink" -> bindCarLinkSettings(view)
            // CarPlay 区块是静态说明，无需绑定
        }
    }

    override fun onResume() {
        super.onResume()
        view?.let {
            if (mode == "hicar") refreshHiCarSettings(it)
            if (mode == "carlink") refreshCarLinkSettings(it)
        }
    }

    // --- HiCar 设置 -------------------------------------------------------

    private fun bindHiCarSettings(root: View) {
        root.findViewById<View>(R.id.da_hicar_transport).setOnClickListener {
            val prefs = WirelessPreferences(requireContext())
            MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
                .setTitle(R.string.hicar_transport)
                .setSingleChoiceItems(
                    arrayOf(getString(R.string.hicar_wireless), getString(R.string.hicar_wired)),
                    if (prefs.hicarWired) 1 else 0,
                ) { dialog, which ->
                    prefs.hicarWired = which == 1
                    dialog.dismiss()
                    onHiCarSettingChanged(root)
                }
                .show()
        }
        root.findViewById<View>(R.id.da_hicar_hotspot).setOnClickListener {
            val prefs = WirelessPreferences(requireContext())
            val checked = !prefs.carHotspot
            if (checked && !syncHiCarHotspotCredentials(prefs)) {
                Toast.makeText(requireContext(), R.string.hicar_hotspot_need_config, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            prefs.carHotspot = checked
            onHiCarSettingChanged(root)
        }
        root.findViewById<View>(R.id.da_hicar_band).setOnClickListener {
            val prefs = WirelessPreferences(requireContext())
            prefs.carHotspotFiveGhz = !prefs.carHotspotFiveGhz
            onHiCarSettingChanged(root)
        }
        root.findViewById<View>(R.id.da_hicar_bt).setOnClickListener { editHiCarBluetoothAddress(root) }
        bindHiCarStreamSettings(root)
        refreshHiCarSettings(root)
    }

    private fun refreshHiCarSettings(root: View) {
        val prefs = WirelessPreferences(requireContext())
        root.findViewById<TextView>(R.id.da_hicar_transport_value).text =
            getString(if (prefs.hicarWired) R.string.hicar_wired else R.string.hicar_wireless)
        root.findViewById<TextView>(R.id.da_hicar_hotspot_value).text =
            getString(if (prefs.carHotspot) R.string.hicar_switch_on else R.string.hicar_switch_off)
        root.findViewById<TextView>(R.id.da_hicar_band_value).text =
            getString(if (prefs.carHotspotFiveGhz) R.string.hicar_band_value_5 else R.string.hicar_band_value_24)
        val address = AppSettings(requireContext()).manualBluetoothAddress
        root.findViewById<TextView>(R.id.da_hicar_bt_value).text =
            address?.takeIf { it.isNotBlank() } ?: getString(R.string.hicar_bt_not_set)
        val audioPrefs = com.qplay.hicar.AudioPreferences(requireContext())
        root.findViewById<TextView>(R.id.da_hicar_nav_stream_value).text =
            io.github.gcbond.openhc.platform.media.AudioStreamChoice.label(audioPrefs.navigationStream)
        root.findViewById<TextView>(R.id.da_hicar_media_stream_value).text =
            io.github.gcbond.openhc.platform.media.AudioStreamChoice.label(audioPrefs.mediaStream)
    }

    /** 车机热点模式需要热点 SSID/密码：没配过就从「连接设置 → 车载热点」同步一份。 */
    private fun syncHiCarHotspotCredentials(prefs: WirelessPreferences): Boolean {
        if (prefs.carHotspotName.isNotEmpty() && prefs.carHotspotPassword.length >= 8) return true
        val settings = Settings(requireContext())
        val name = settings.hotspotSsid
        val password = settings.hotspotPassword
        if (name.isEmpty() || password.length < 8) return false
        prefs.carHotspotName = name
        prefs.carHotspotPassword = password
        return true
    }

    /** 配置改动后刷新界面；无线会话若已在等待/投屏，先停掉，保证下次按新参数协商。 */
    private fun onHiCarSettingChanged(root: View) {
        refreshHiCarSettings(root)
        runCatching {
            val app = requireActivity().application as? com.qplay.hicar.HiCarApp ?: return@runCatching
            if (app.wirelessIfCreated?.state?.value?.active == true) app.wireless.stop()
        }
    }

    private fun editHiCarBluetoothAddress(root: View) {
        val ctx = requireContext()
        val appSettings = AppSettings(ctx)
        val input = EditText(ctx).apply {
            hint = "AA:BB:CC:DD:EE:FF"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(appSettings.manualBluetoothAddress.orEmpty())
            setSelection(text.length)
        }
        MaterialAlertDialogBuilder(ctx, R.style.DarkAlertDialog)
            .setTitle(R.string.hicar_bt_address)
            .setMessage(getString(R.string.hicar_bt_help))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val normalized = BluetoothAddressPolicy.normalize(input.text?.toString())
                if (normalized == null) {
                    Toast.makeText(ctx, R.string.hicar_bt_address_invalid, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                appSettings.manualBluetoothAddress = normalized
                refreshHiCarSettings(root)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 声道选择：自动或 1~20 号（车机厂商加的声道号，编号同 DiPlay）。 */
    private fun editStreamChannel(
        root: View,
        current: Int,
        onSave: (Int) -> Unit,
    ) {
        val labels = (0..20).map { if (it == 0) "自动" else "$it 号" }
        val checked = labels.indexOf(if (current == 0) "自动" else "${current} 号").coerceAtLeast(0)
        android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_list_item_single_choice, labels,
        ).let { adapter ->
            MaterialAlertDialogBuilder(requireContext(), R.style.DarkAlertDialog)
                .setTitle(if (current == 0) "自动或 1~20 号" else "选择声道")
                .setSingleChoiceItems(adapter, checked) { _, which ->
                    onSave(which)
                    refreshHiCarSettings(root)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** 声道选择回调：保存到 AudioPreferences。 */
    private fun bindHiCarStreamSettings(root: View) {
        val prefs = com.qplay.hicar.AudioPreferences(requireContext())
        root.findViewById<View>(R.id.da_hicar_nav_stream).setOnClickListener {
            editStreamChannel(root, prefs.navigationStream) { value ->
                prefs.navigationStream = value
            }
        }
        root.findViewById<View>(R.id.da_hicar_media_stream).setOnClickListener {
            editStreamChannel(root, prefs.mediaStream) { value ->
                prefs.mediaStream = value
            }
        }
        refreshHiCarSettings(root)
    }

    // --- CarLink 设置 ------------------------------------------------------

    private fun bindCarLinkSettings(root: View) {
        val app = App.provide(requireContext())
        // 连接方式（无线 / 有线）：通道严格互斥，切档即生效。
        root.findViewById<View>(R.id.mode_carlink_transport).setOnClickListener {
            val wantUsb = !app.settings.usbLinkPreferred
            if (app.settings.usbLinkPreferred == wantUsb) return@setOnClickListener
            app.settings.usbLinkPreferred = wantUsb
            AppLog.i("ModeSettings(CarLink): 连接方式 → " + (if (wantUsb) "有线" else "无线") + "（严格互斥：切换通道）")
            runCatching { app.icocaBridge.switchLinkChannel(wantUsb) }
            if (CarLifeManager.isSessionActive() || CarLifeManager.state.value.connected) {
                runCatching { CarLifeManager.disconnect() }
                AppLog.i("ModeSettings(CarLink): 已断开 CarLife 旧链路")
            }
            refreshCarLinkSettings(root)
        }
        // 分辨率（2K / 1080p）：改档需重连生效。
        root.findViewById<View>(R.id.mode_carlink_resolution).setOnClickListener {
            val want1080 = app.settings.castResolution != 1
            if (app.settings.castResolution == (if (want1080) 1 else 0)) return@setOnClickListener
            app.settings.castResolution = if (want1080) 1 else 0
            AppLog.i("ModeSettings(CarLink): 分辨率 → " + (if (want1080) "1080p" else "2K") + "（改档需重连生效）")
            runCatching { app.icocaBridge.reinitForResolution() }
            Toast.makeText(requireContext(), R.string.cast_res_changed, Toast.LENGTH_SHORT).show()
            refreshCarLinkSettings(root)
        }
        // 帧率（30帧 / 60帧）：只写偏好，下次连接生效。
        root.findViewById<View>(R.id.mode_carlink_fps).setOnClickListener {
            val fps = if (app.settings.castFps == 30) 60 else 30
            if (app.settings.castFps == fps) return@setOnClickListener
            app.settings.castFps = fps
            AppLog.i("ModeSettings(CarLink): 帧率 → " + fps + "fps（下次连接生效）")
            refreshCarLinkSettings(root)
        }
        refreshCarLinkSettings(root)
    }

    private fun refreshCarLinkSettings(root: View) {
        val settings = Settings(requireContext())
        root.findViewById<TextView>(R.id.mode_carlink_transport_value).text =
            getString(if (settings.usbLinkPreferred) R.string.link_mode_usb else R.string.link_mode_wireless)
        root.findViewById<TextView>(R.id.mode_carlink_resolution_value).text =
            getString(if (settings.castResolution == 1) R.string.cast_res_1080 else R.string.cast_res_2k)
        root.findViewById<TextView>(R.id.mode_carlink_fps_value).text =
            getString(if (settings.castFps == 60) R.string.cast_fps_60 else R.string.cast_fps_30)
    }

    companion object {
        private const val ARG_MODE = "mode"
        private val MODES = setOf("hicar", "carlink", "carplay")
    }
}
