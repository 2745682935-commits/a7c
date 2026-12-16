package com.sony.a7cmonitor

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.sony.a7cmonitor.USB_PERMISSION"
    }

    private lateinit var usbManager: UsbManager
    private lateinit var ptpClient: SonyPtpClient

    private lateinit var previewSurface: SurfaceView
    private lateinit var standbyPanel: LinearLayout
    private lateinit var hudOverlay: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var fpsText: TextView

    private lateinit var btnConnect: Button
    private lateinit var btnShowLogStandby: Button
    private lateinit var btnMirror: TextView
    private lateinit var btnFill: TextView
    private lateinit var btnFastMode: TextView
    private lateinit var btnLogHud: TextView
    private lateinit var btnDisconnect: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStreaming = AtomicBoolean(false)
    private val surfaceReady = AtomicBoolean(false)
    private var streamThread: Thread? = null

    @Volatile
    private var mirrorEnabled = false

    @Volatile
    private var fillScreenEnabled = false

    private val logLines = ArrayDeque<String>(120)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val hideHudRunnable = Runnable {
        if (isStreaming.get()) {
            hudOverlay.visibility = View.GONE
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = getParcelableDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        appendLog("已获得 USB 权限，开始连接...")
                        startLiveViewSession(device)
                    } else {
                        appendLog("用户拒绝了 USB 权限")
                        updateStatus("未授予 USB 权限，请重试")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    appendLog("检测到 USB 设备接入")
                    tryConnectCamera()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    appendLog("USB 设备已断开")
                    stopLiveViewSession("相机已断开连接")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        ptpClient = SonyPtpClient(usbManager) { msg -> appendLog(msg) }

        bindViews()
        setupListeners()
        registerUsbReceivers()

        mainHandler.postDelayed({ tryConnectCamera() }, 400)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            tryConnectCamera()
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun bindViews() {
        previewSurface = findViewById(R.id.previewSurface)
        standbyPanel = findViewById(R.id.standbyPanel)
        hudOverlay = findViewById(R.id.hudOverlay)
        statusText = findViewById(R.id.statusText)
        fpsText = findViewById(R.id.fpsText)

        btnConnect = findViewById(R.id.btnConnect)
        btnShowLogStandby = findViewById(R.id.btnShowLogStandby)
        btnMirror = findViewById(R.id.btnMirror)
        btnFill = findViewById(R.id.btnFill)
        btnFastMode = findViewById(R.id.btnFastMode)
        btnLogHud = findViewById(R.id.btnLogHud)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        previewSurface.holder.addCallback(this)
    }

    private fun setupListeners() {
        btnConnect.setOnClickListener { tryConnectCamera() }
        btnShowLogStandby.setOnClickListener { showLogDialog() }
        btnLogHud.setOnClickListener { showLogDialog() }

        btnDisconnect.setOnClickListener {
            stopLiveViewSession("已手动断开连接")
        }

        previewSurface.setOnClickListener {
            if (!isStreaming.get()) return@setOnClickListener
            if (hudOverlay.visibility == View.VISIBLE) {
                hudOverlay.visibility = View.GONE
                mainHandler.removeCallbacks(hideHudRunnable)
            } else {
                showHudTemporarily()
            }
        }

        btnMirror.setOnClickListener {
            mirrorEnabled = !mirrorEnabled
            updateToggleStyle(btnMirror, mirrorEnabled)
            showHudTemporarily()
        }

        btnFill.setOnClickListener {
            fillScreenEnabled = !fillScreenEnabled
            updateToggleStyle(btnFill, fillScreenEnabled)
            showHudTemporarily()
        }

        btnFastMode.setOnClickListener {
            ptpClient.skipObjectInfo = !ptpClient.skipObjectInfo
            updateToggleStyle(btnFastMode, ptpClient.skipObjectInfo)
            appendLog("提速模式(跳过ObjectInfo): ${if (ptpClient.skipObjectInfo) "开" else "关"}")
            showHudTemporarily()
        }
    }

    private fun updateToggleStyle(view: TextView, active: Boolean) {
        view.setBackgroundResource(
            if (active) R.drawable.bg_pill_btn_active else R.drawable.bg_pill_btn
        )
    }

    private fun showHudTemporarily() {
        hudOverlay.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, 4500)
    }

    private fun registerUsbReceivers() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun tryConnectCamera() {
        if (isStreaming.get()) return
        val device = ptpClient.findSonyPtpDevice()
        if (device == null) {
            val count = usbManager.deviceList.size
            appendLog("未扫描到索尼相机 (当前 USB 设备数: $count)")
            updateStatus("未检测到相机：请检查数据线、手机 OTG 及 A7C 电脑遥控模式")
            return
        }

        if (usbManager.hasPermission(device)) {
            startLiveViewSession(device)
        } else {
            appendLog("请求 USB 访问权限...")
            updateStatus("请在弹窗中点击“允许”访问相机...")
            val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(this, 0, permIntent, flags)
            usbManager.requestPermission(device, pendingIntent)
        }
    }

    private fun startLiveViewSession(device: UsbDevice) {
        if (!isStreaming.compareAndSet(false, true)) return
        updateStatus("正在与 A7C 握手建立连接...")

        streamThread = Thread {
            try {
                val ok = ptpClient.connectAndHandshake(device)
                if (!ok) {
                    stopLiveViewSession("握手失败，请点“查看连接日志”排查")
                    return@Thread
                }

                mainHandler.post {
                    standbyPanel.visibility = View.GONE
                    showHudTemporarily()
                }

                var frameCount = 0
                var lastFpsTs = System.currentTimeMillis()
                var firstFrame = true
                var emptyStreak = 0

                val decodeOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }

                while (isStreaming.get()) {
                    val jpeg = ptpClient.fetchLiveViewFrame(forceInfo = firstFrame)
                    if (jpeg == null) {
                        emptyStreak++
                        Thread.sleep(if (emptyStreak < 10) 12L else 30L)
                        continue
                    }

                    firstFrame = false
                    emptyStreak = 0

                    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, decodeOpts)
                    if (bmp != null) {
                        renderBitmapToSurface(bmp)
                        val bw = bmp.width
                        val bh = bmp.height
                        bmp.recycle()

                        frameCount++
                        val now = System.currentTimeMillis()
                        val elapsed = now - lastFpsTs
                        if (elapsed >= 800) {
                            val fps = frameCount * 1000.0 / elapsed
                            frameCount = 0
                            lastFpsTs = now
                            mainHandler.post {
                                fpsText.text = String.format(
                                    Locale.US,
                                    "LIVE | %.1f FPS | %dx%d",
                                    fps,
                                    bw,
                                    bh
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                appendLog("传输异常: ${e.message}")
                stopLiveViewSession("连接中断: ${e.message ?: "请重新插拔数据线"}")
            }
        }.apply {
            name = "SonyA7C-LiveView"
            start()
        }
    }

    private fun renderBitmapToSurface(bitmap: Bitmap) {
        if (!surfaceReady.get()) return
        val holder = previewSurface.holder
        val canvas = try {
            holder.lockCanvas()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            canvas.drawColor(Color.BLACK)
            val cw = canvas.width.toFloat()
            val ch = canvas.height.toFloat()
            val bw = bitmap.width.toFloat()
            val bh = bitmap.height.toFloat()

            val scale = if (fillScreenEnabled) {
                maxOf(cw / bw, ch / bh)
            } else {
                minOf(cw / bw, ch / bh)
            }

            val dx = (cw - bw * scale) / 2f
            val dy = (ch - bh * scale) / 2f

            val matrix = Matrix()
            if (mirrorEnabled) {
                matrix.postScale(-scale, scale)
                matrix.postTranslate(dx + bw * scale, dy)
            } else {
                matrix.postScale(scale, scale)
                matrix.postTranslate(dx, dy)
            }
            canvas.drawBitmap(bitmap, matrix, drawPaint)
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
            }
        }
    }

    private fun stopLiveViewSession(reason: String) {
        isStreaming.set(false)
        ptpClient.disconnect()
        mainHandler.post {
            mainHandler.removeCallbacks(hideHudRunnable)
            hudOverlay.visibility = View.GONE
            standbyPanel.visibility = View.VISIBLE
            statusText.text = reason
        }
    }

    private fun updateStatus(msg: String) {
        mainHandler.post { statusText.text = msg }
    }

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logLines) {
            if (logLines.size >= 120) logLines.removeFirst()
            logLines.addLast(line)
        }
    }

    private fun showLogDialog() {
        val content = synchronized(logLines) {
            if (logLines.isEmpty()) "暂无日志" else logLines.joinToString("/n")
        }
        AlertDialog.Builder(this)
            .setTitle("USB / PTP 连接日志")
            .setMessage(content)
            .setPositiveButton("复制日志") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("A7CLog", content))
                Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady.set(true)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady.set(true)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady.set(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        isStreaming.set(false)
        ptpClient.disconnect()
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
    }
}
