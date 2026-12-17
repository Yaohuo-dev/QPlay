package com.qplay.app

import android.app.PendingIntent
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
 * <h3>0.7.18 新增：主动请求 USB 授权</h3>
 *
 * <p>拆包对照 CarLink 2.0（com.syncore.carlink 13.0515）：它有 [UsbPlugForwarder] 在设备接入时
 * 主动调 [UsbManager.requestPermission] → 系统弹「要允许…访问…吗？」框 → 用户点允许 → 权限到手。
 * 我们注入的 SDK 从头到尾没调过 requestPermission，只靠清单 USB 过滤器自动授权——标准 ROM 上通，
 * 定制 ROM（车友那台 OPPO，Android 9 test-keys）上不通（perms 一直 false、不弹框、认线卡死）。
 * 这里补上主动请求：接入无权限就调 requestPermission，跟 CarLink 同款机制。
 */
class UsbPlugMonitor : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                val device = extractDevice(intent)
                if (device == null) {
                    AppLog.i("USB 接入（广播未携带设备信息）｜ 当前档位：${currentTabLabel(context)}")
                    return
                }
                val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                // 0.8.2：有线档会话被微信等推送打断（手机 USB 重新枚举）后，手机重新接入时
                // 主动补调 AOA 重连 —— 无线不受影响（不依赖 USB）。仅当生效有线档且无活跃会话时触发，
                // 避免在活跃会话里多余动作；restoreAoa 幂等，与 SDK 轮询双保险。
                val manager = try {
                    com.andrerinas.openheadunit.App.provide(context).icocaBridge.manager
                } catch (_: Throwable) { null }
                if (manager != null && manager.isUsbLinkPreferred() && !manager.isSessionActive()) {
                    manager.reconnectWired()
                }
                // 0.7.18：主动请求授权（CarLink 同款机制）。无权限才请求，有权限直接记日志。
                if (usbManager != null && !usbManager.hasPermission(device)) {
                    AppLog.i("USB 接入：${device.deviceName}（无权限）→ 主动请求 USB 授权")
                    val pi = PendingIntent.getBroadcast(
                        context, 0,
                        Intent(context, UsbPlugMonitor::class.java).apply {
                            setAction("android.hardware.usb.action.USB_PERMISSION")
                        },
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                        else
                            PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    usbManager.requestPermission(device, pi)
                } else {
                    logAttach(context, device, "接入")
                }
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val device = extractDevice(intent)
                if (device == null) {
                    AppLog.i("USB 拔出（广播未携带设备信息）｜ 当前档位：${currentTabLabel(context)}")
                    return
                }
                logAttach(context, device, "拔出")
            }
            "android.hardware.usb.action.USB_PERMISSION" -> {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val device = extractDevice(intent)
                val name = device?.deviceName ?: "?"
                if (granted) AppLog.i("USB 授权已授予：$name ｜ SDK 将在下次轮询拿到设备")
                else AppLog.i("USB 授权被拒绝：$name")
            }
        }
    }

    private fun logAttach(context: Context, device: UsbDevice, verb: String) {
        val aoaHint = if (device.vendorId == 0x18D1) "（AOA 配件模式）" else ""
        val ids = "vid=0x%04X pid=0x%04X class=${device.deviceClass}".format(device.vendorId, device.productId)
        AppLog.i("USB $verb：${device.deviceName} $ids$aoaHint ｜ 当前档位：${currentTabLabel(context)}")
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
        /**
         * 本监测点最近一次被注册的时刻（0 = 没注册）。
         *
         * <p>0.7.16：这个监测点挂在 {@code AapService} 里动态注册，而 AapService 只在
         * 「开机自启 / 亮屏自启」打开时才启动 —— 关着的时候它压根不存在，报障日志里
         * 一条 USB 行都没有，很容易被误读成「车机没枚举到手机」。把注册时刻摄进设备信息
         * 报告，就能一眼分清「没事件」是没人监听还是真的没插上。
         *
         * <p>0.7.18：改由 [ensureRegistered] 幂等注册，ICCOA SDK 就绪时（[IccoaManager.onInitSuccess]）
         * 也会调一次 —— 不依赖 AapService 自启开关，SDK 活着监测点就活着。
         */
        @Volatile
        var registeredAt: Long = 0L
            private set

        @JvmStatic
        fun markRegistered(at: Long) {
            registeredAt = at
        }

        @JvmStatic
        fun ensureRegistered(context: Context) {
            if (registeredAt != 0L) return
            // RECEIVER_EXPORTED 必须带：USB_PERMISSION 回执是系统跨进程发来的，Android 14+
            // 强制要求非纯系统广播的动态注册显式声明导出标志，否则 SecurityException（AapService
            // 创建即崩）。0.7.18 首版漏了这行，K20 Pro（API 36）实测打开 APP 崩溃。
            androidx.core.content.ContextCompat.registerReceiver(
                context, UsbPlugMonitor(), filter(),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
            markRegistered(System.currentTimeMillis())
            AppLog.i("USB 插拔监测点 + 主动授权请求已注册（ICCOA SDK 就绪）")
        }

        fun filter(): IntentFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction("android.hardware.usb.action.USB_PERMISSION")
        }
    }
}
