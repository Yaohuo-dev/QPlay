package com.andrerinas.openheadunit.carlife

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.OwnScreenStart

/**
 * CarLife 投屏页：全屏 SurfaceView，承载百度 CarLife H.264 视频流。
 *
 * 与 IcocaProjectionActivity 同构：
 *   - 单独 taskAffinity，切屏不重建 Surface
 *   - SurfaceHolder.Callback 绑定解码器
 *   - Back 键返回首页
 */
class CarLifeProjectionActivity : AppCompatActivity() {

    private lateinit var surfaceView: SurfaceView
    private lateinit var surfaceHost: FrameLayout
    private var surfaceBound = false
    private var lastW = 0
    private var lastH = 0
    private var videoW = 0
    private var videoH = 0

    /** 视频尺寸回调（等比缩放用）；onDestroy 里要摘掉，避免 Activity 泄漏。 */
    private val onVideoSize: (Int, Int) -> Unit = { w, h ->
        videoW = w
        videoH = h
        fitSurfaceToVideo()
    }

    /** 拔线即断开并回首页：用户拔线就是要走了，不该停在"正在连接"界面。 */
    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                AppLog.i("CarLifeProjection: USB 拔出 — 立即断开并回首页")
                CarLifeManager.disconnect()
                exitToHome()
            }
        }
    }

    /**
     * 方向盘方控 MediaSession：车机系统把方向盘媒体键派给"最近活跃 MediaSession"，
     * 而不是发 MEDIA_BUTTON 广播。没有这个会话，方控按键被车机系统直接消费，到不了手机端。
     * 和 CarLink 的 SteeringWheelKeyForwarder 同构。
     */
    private var mediaSession: MediaSession? = null

    private fun createMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(applicationContext, "CarLifeSteeringWheel")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val event = mediaButtonIntent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    ?: return super.onMediaButtonEvent(mediaButtonIntent)
                if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
                val isDown = event.action == android.view.KeyEvent.ACTION_DOWN
                AppLog.i("CarLifeProjection: MediaSession key code=${event.keyCode} action=${if (isDown) "DOWN" else "UP"}")
                val ok = CarLifePlusBridge.sendHardKey(event.keyCode)
                AppLog.i("CarLifeProjection: MediaSession -> CarLife+ sendHardKey=$event.keyCode -> $ok")
                return ok || super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.setPlaybackState(PlaybackState.Builder()
            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP)
            .build())
        mediaSession = session
        AppLog.i("CarLifeProjection: MediaSession created — 方控按键将被转发到手机端")
    }

    private fun releaseMediaSession() {
        mediaSession?.let {
            it.release()
            mediaSession = null
            AppLog.i("CarLifeProjection: MediaSession released")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与首页「旋转显示」保持一致（2026-12-03）。
        // 投屏页方向：优先用 Settings.projectionOrientation（默认跟随启动页）。
        com.andrerinas.openheadunit.utils.ScreenOrientationLock.apply(this, projectionScope = true)
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_carlife_projection)

        surfaceView = findViewById(R.id.carlife_surface)
        surfaceView.holder.addCallback(surfaceCallback)
        surfaceHost = findViewById(R.id.carlife_surface_host)
        surfaceHost.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitSurfaceToVideo() }
        CarLifeManager.onVideoSizeUi = onVideoSize

        // 初始化 CarLife SDK
        CarLifeManager.init(applicationContext)
        // 首页的 CarLife 入口本轮固定 USB 有线（AOA），不读取 CarLink 的全局通道偏好。
        val wireless = false
        AppLog.i("CarLifeProjection: link = ${if (wireless) "wireless" else "usb(AOA)"}")
        // 已连接的 CarLife+ 会话只补绑 Surface；历史无线会话则断开并改走本轮开放的 USB 有线。
        if (CarLifeManager.state.value.connected && CarLifeManager.isWirelessMode() != wireless) {
            AppLog.i("CarLifeProjection: 档位变了（wireless=${!wireless} -> $wireless），先断开再按新档位重连")
            CarLifeManager.disconnect()
            CarLifeManager.startConnect(wireless)
        } else if (CarLifeManager.state.value.connected) {
            AppLog.i("CarLifeProjection: 已连接，跳过重连")
            // 保留统一兜底；当前实现不会为 USB 启动无线扫描。
            CarLifeManager.ensureWirelessScanning(wireless)
            com.qplay.app.floating.ProjectionRegistry.enter(this)
        } else {
            CarLifeManager.startConnect(wireless)
        }

        // 连接明细状态（2026-12-03）：SDK 的进度消息现在真的能收到了，逐条显示出来。
        // 连接成功后隐藏遮罩，露出 SurfaceView。
        val loading = findViewById<View>(R.id.carlife_loading)
        val statusText = findViewById<android.widget.TextView>(R.id.carlife_status)
        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                CarLifeManager.state.collect { s ->
                    statusText.text = s.message
                    if (s.connected) {
                        loading.visibility = View.GONE
                    } else {
                        loading.visibility = View.VISIBLE
                        // 失败态把进度环停掉，改成一句能看懂的原因，别再假装还在努力。
                        statusText.alpha = if (s.failed) 1f else 0.7f
                        statusText.setTextColor(
                            if (s.failed) 0xFFFF8A80.toInt() else 0xB3FFFFFF.toInt()
                        )
                    }
                    AppLog.i("CarLifeProjection: state connected=${s.connected} progress=${s.progress} msg=${s.message}")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // CarLife 首页当前只开放 USB 有线；这里保留幂等兜底，但不启动无线扫描。
        val wireless = false
        CarLifeManager.ensureWirelessScanning(wireless)
        // 监听拔线：立即断开回首页，不停在"正在连接"界面。
        registerReceiver(usbDetachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED))
        // 创建 MediaSession：车机系统把方向盘媒体键派给"最近活跃 MediaSession"。
        createMediaSession()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(usbDetachReceiver) } catch (_: Exception) {}
        releaseMediaSession()
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            val w = holder.surfaceFrame.width()
            val h = holder.surfaceFrame.height()
            AppLog.i("CarLifeProjection: surfaceCreated ${w}x${h}")
            CarLifeManager.bindSurface(holder.surface, w, h)
            surfaceBound = true
            lastW = w
            lastH = h
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
            AppLog.i("CarLifeProjection: surfaceChanged ${w}x${h}")
            if (w <= 0 || h <= 0) {
                return
            }
            // ★ 2026-12-03：旋转不重建只回调 surfaceChanged，方向变了必须重绑（由 CarLifeManager
            //   判断「协商方向 ↔ 屏幕方向」不一致并整段重连，补发 0x18007 对端不认）。
            //   只是同方向的尺寸变化（等比缩放留蓝边）不动解码器，否则会反复重建 Surface 冲突。
            val orientationChanged = surfaceBound && (w > h) != (lastW > lastH)
            val resized = w != lastW || h != lastH
            if (!surfaceBound || orientationChanged) {
                lastW = w
                lastH = h
                surfaceBound = true
                CarLifeManager.bindSurface(holder.surface, w, h)
            } else if (resized) {
                lastW = w
                lastH = h
                AppLog.i("CarLifeProjection: surface resized ${w}x${h}（方向未变，解码器保持运行）")
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            AppLog.i("CarLifeProjection: surfaceDestroyed")
            CarLifeManager.unbindSurface()
            surfaceBound = false
            lastW = 0
            lastH = 0
        }
    }

    /** 触摸事件回传到手机端。 */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        CarLifeManager.sendTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onBackPressed() {
        if (com.qplay.app.floating.ProjectionExit.backToDesktop(this)) return
        exitToHome()
    }

    /** 回首页但**保持会话**（断开连接改到启动页做，2026-12-03 用户要求）。 */
    private fun exitToHome() {
        val intent = Intent(this, com.andrerinas.openheadunit.main.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        OwnScreenStart.start(this, intent)
        finish()
    }

    /** 视频等比缩放居中，多出来的部分露蓝色底（旋转后不留黑边/不压扁）。 */
    private fun fitSurfaceToVideo() {
        if (videoW <= 0 || videoH <= 0) {
            return
        }
        val hostW = surfaceHost.width
        val hostH = surfaceHost.height
        if (hostW <= 0 || hostH <= 0) {
            return
        }
        val scale = minOf(hostW.toFloat() / videoW, hostH.toFloat() / videoH)
        val w = Math.round(videoW * scale)
        val h = Math.round(videoH * scale)
        val lp = surfaceView.layoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            surfaceView.layoutParams = lp
            AppLog.i("CarLifeProjection: letterbox ${videoW}x${videoH} -> ${w}x${h} (host ${hostW}x${hostH})")
        }
    }

    override fun onDestroy() {
        com.qplay.app.floating.ProjectionRegistry.leave(this)
        releaseMediaSession()
        // 摘掉视频尺寸回调，避免静态单例持有已销毁的 Activity。
        if (CarLifeManager.onVideoSizeUi === onVideoSize) {
            CarLifeManager.onVideoSizeUi = null
        }
        super.onDestroy()
        // 只解绑 Surface，不停会话：断开连接在启动页控制（2026-12-03 用户要求）。
        CarLifeManager.unbindSurface()
        AppLog.i("CarLifeProjection: onDestroy")
    }

    companion object {
        fun intent(context: android.app.Activity): Intent =
            Intent(context, CarLifeProjectionActivity::class.java)
    }
}
