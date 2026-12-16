package com.qplay.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ProjectionMode

/**
 * USB 插拔观测点（0.7.14，QQ 群报障「OPPO 车联有线死活检测不到」催生）。
 *
 * <h3>为什么非补不可</h3>
 *
 * <p>ICCOA 的有线检测（`enableUsbDeviceDetection`）整个跑在 SDK 内部，插没插线、系统有没有
 * 枚举到设备，报表里之前一片空白。报障日志里只见「已启用 USB 有线通道：插上数据线即可尝试连接」
 * 反复刷屏、没有任何接入事件 —— 分不清是「车机口/线不通数据」还是「通了但协议没接上」，
 * 而这两种情况的处置完全不同。手机用数据线接到主机口，哪怕手机端选「仅充电」，系统层也一定会
 * 枚举出 USB 设备；连 ATTACH 事件都没有，基本可断定数据没到车机（充电口/充电线）。
 *
 * <h3>记录什么</h3>
 *
 * <p>接入/拔出事件 + 设备名 + VID/PID + class + **当前档位**（选哪个 Tab 就是哪个的日志：
 * CarLink / CarPlay / HiCar，无线/有线随设置）。只读状态、只写日志（AppLog →
 * DiagnosticJournal 无条件收录，设备信息报告「最近连接会话」直接可见），不触发任何连接逻辑。
 */
class UsbPlugMonitor : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val verb = when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> "接入"
            UsbManager.ACTION_USB_DEVICE_DETACHED -> "拔出"
            else -> action.substringAfterLast('.')
        }
        val device = extractDevice(intent)
        if (device == null) {
            // 正常系统广播一定带 EXTRA_DEVICE；走到这里说明 ROM 实现不标准 ——
            // 事件本身仍有诊断价值（至少证明插拔动作到了系统层），照样记录。
            AppLog.i("USB $verb（广播未携带设备信息）｜ 当前档位：${currentTabLabel(context)}")
            return
        }
        // AOA 配件模式的 Google VID 是 0x18D1 —— 手机已被上一会话留在配件模式时能直接看出来。
        val aoaHint = if (device.vendorId == 0x18D1) "（AOA 配件模式）" else ""
        val ids = "vid=0x%04X pid=0x%04X class=${device.deviceClass}".format(device.vendorId, device.productId)
        AppLog.i(
            "USB $verb：${device.deviceName} $ids$aoaHint ｜ 当前档位：${currentTabLabel(context)}"
        )
    }

    private fun extractDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    /** 档位标签：HiCar Tab 优先，其次投屏模式（CarLink/CarPlay），再带无线/有线。 */
    private fun currentTabLabel(context: Context): String {
        val link = try {
            if (App.provide(context).settings.usbLinkPreferred) "有线" else "无线"
        } catch (_: Throwable) {
            "?"
        }
        val tab = try {
            if (com.qplay.hicar.WirelessPreferences(context).homeHiCarTab) "HiCar"
            else ProjectionMode.current(context).label
        } catch (_: Throwable) {
            "?"
        }
        return "$tab·$link"
    }

    companion object {
        fun filter(): IntentFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
    }
}
