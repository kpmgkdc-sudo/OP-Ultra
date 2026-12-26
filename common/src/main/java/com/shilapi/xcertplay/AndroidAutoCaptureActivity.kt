package com.shilapi.xcertplay

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.heavendoor.ultralab.UltraEngine
import rikka.shizuku.Shizuku

class AndroidAutoCaptureActivity : Activity() {

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var statusText: TextView
    private val uiHandler = Handler(Looper.getMainLooper())

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku 已授权！正在连接...", Toast.LENGTH_SHORT).show()
                val engine = UltraEngine.get(applicationContext)
                engine.selectNativeReader(false)
            } else {
                Toast.makeText(this, "Shizuku 授权被拒绝", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val refreshTask = object : Runnable {
        override fun run() {
            val engine = UltraEngine.peek()
            val engineInfo = if (engine == null) {
                "引擎: 未初始化"
            } else {
                val snap = engine.snapshot()
                val fs = snap.optString("frameServer", "未知")
                val backend = snap.optString("readerBackend", "未知")
                "后端: $backend\n服务: ${engine.status}\n投射: ${engine.projectionStatus()}\n帧服务: $fs"
            }
            statusText.text = "推流状态：\n${AndroidAutoRelay.debugStatus}\n\n$engineInfo"
            uiHandler.postDelayed(this, 500)
        }
    }

    companion object {
        private const val REQ_CAPTURE = 9001
        private const val REQ_SHIZUKU = 9002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(48, 48, 48, 48)
        }

        statusText = TextView(this).apply {
            text = "Android Auto 仪表盘投射\n（点击下方按钮授权屏幕捕获）"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }

        val startBtn = Button(this).apply {
            text = "开始投射到仪表盘"
            setOnClickListener {
                startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE)
            }
        }

        val shizukuBtn = Button(this).apply {
            text = "授权并连接 Shizuku 后端"
            setOnClickListener {
                try {
                    if (!Shizuku.pingBinder()) {
                        Toast.makeText(this@AndroidAutoCaptureActivity, "Shizuku 服务未运行，请先启动 Shizuku", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                        Shizuku.requestPermission(REQ_SHIZUKU)
                    } else {
                        val engine = UltraEngine.get(applicationContext)
                        engine.selectNativeReader(false)
                        Toast.makeText(this@AndroidAutoCaptureActivity, "Shizuku 已授权，正在重连...", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Throwable) {
                    Toast.makeText(this@AndroidAutoCaptureActivity, "Shizuku 异常: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        val stopBtn = Button(this).apply {
            text = "停止投射"
            setOnClickListener {
                AndroidAutoRelay.stop()
                Toast.makeText(this@AndroidAutoCaptureActivity, "已停止投射", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(statusText)
        layout.addView(startBtn)
        layout.addView(shizukuBtn)
        layout.addView(stopBtn)
        setContentView(layout)
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(refreshTask)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val projection = projectionManager.getMediaProjection(resultCode, data)
                if (projection != null) {
                    val metrics = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    windowManager.defaultDisplay.getRealMetrics(metrics)

                    AndroidAutoRelay.start(
                        context = this,
                        projection = projection,
                        screenWidth = metrics.widthPixels,
                        screenHeight = metrics.heightPixels,
                        screenDpi = metrics.densityDpi
                    )
                    Toast.makeText(this, "投射已启动", Toast.LENGTH_SHORT).show()
                }
            } else {
                AndroidAutoRelay.debugStatus = "未授予屏幕捕获权限"
            }
        }
    }
}
