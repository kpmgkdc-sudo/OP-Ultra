package com.shilapi.xcertplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.heavendoor.ultralab.UltraEngine
import com.heavendoor.ultralab.UltraMapBuffers
import com.heavendoor.ultralab.UltraOutputMode
import com.heavendoor.ultralab.UltraPerformanceBudget
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object AndroidAutoRelay {
    private const val TARGET_W = 1920
    private const val TARGET_H = 720

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aa-ultra-copy").apply { isDaemon = true }
    }
    private val pending = AtomicBoolean()

    @Volatile private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var task: ScheduledFuture<*>? = null

    @Volatile private var generation = 0L
    private var lastCaptureAt = 0L

    private var srcBitmap: Bitmap? = null
    private var dstBitmap: Bitmap? = null
    private var dstCanvas: Canvas? = null

    @Volatile var cropRect: Rect? = null

    // 实时诊断信息，直接显示在界面上
    @Volatile var debugStatus: String = "未启动"
    @Volatile var framesSent: Long = 0L

    @JvmStatic
    @Synchronized
    fun start(
        context: Context,
        projection: MediaProjection,
        screenWidth: Int,
        screenHeight: Int,
        screenDpi: Int
    ) {
        stop()
        UltraMapRelay.pause()
        framesSent = 0L
        debugStatus = "正在初始化 UltraEngine..."

        // 自动初始化并拉起 OP-Ultra 引擎，切到 ULTRA 模式
        val engine = UltraEngine.get(context.applicationContext)
        engine.setProjectionMode(UltraOutputMode.ULTRA)
        if (!engine.started()) {
            engine.start()
        }
        // 再次暂停原 CarPlay 中继，避免 engine.start() 把它重新拉起
        UltraMapRelay.pause()

        debugStatus = "已拿到录屏权限，正在初始化虚拟屏幕..."

        mediaProjection = projection
        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "OPUltraAA",
            screenWidth,
            screenHeight,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        val owner = ++generation
        lastCaptureAt = 0L

        task = worker.scheduleAtFixedRate({
            val now = SystemClock.elapsedRealtime()
            if (now - lastCaptureAt < UltraPerformanceBudget.captureIntervalMs()) return@scheduleAtFixedRate
            if (!pending.compareAndSet(false, true)) return@scheduleAtFixedRate

            var delivered = false
            try {
                val activeEngine = UltraEngine.peek()
                if (activeEngine == null) {
                    debugStatus = "拦截: UltraEngine 为 null（原版 OP-Ultra 引擎未初始化）"
                    return@scheduleAtFixedRate
                }
                if (!activeEngine.started()) {
                    debugStatus = "拦截: engine.started() 为 false（仪表服务未启动）"
                    return@scheduleAtFixedRate
                }
                if (!activeEngine.ultraMode()) {
                    debugStatus = "拦截: engine.ultraMode() 为 false（未处于 Ultra 模式）"
                    return@scheduleAtFixedRate
                }
                if (owner != generation) return@scheduleAtFixedRate

                val image = reader.acquireLatestImage()
                if (image == null) {
                    debugStatus = "等待画面: ImageReader 暂无新帧"
                    return@scheduleAtFixedRate
                }
                val frameTime = SystemClock.elapsedRealtime()
                lastCaptureAt = frameTime

                val outBitmap = try {
                    val planes = image.planes
                    val buffer = planes[0].buffer
                    val pixelStride = planes[0].pixelStride
                    val rowStride = planes[0].rowStride
                    val rowPadding = rowStride - pixelStride * screenWidth

                    val rawW = screenWidth + rowPadding / pixelStride
                    var sBmp = srcBitmap
                    if (sBmp == null || sBmp.width != rawW || sBmp.height != screenHeight) {
                        sBmp?.recycle()
                        sBmp = Bitmap.createBitmap(rawW, screenHeight, Bitmap.Config.ARGB_8888)
                        srcBitmap = sBmp
                    }
                    buffer.rewind()
                    sBmp.copyPixelsFromBuffer(buffer)

                    var dBmp = dstBitmap
                    var canvas = dstCanvas
                    if (dBmp == null || dBmp.isRecycled) {
                        dBmp = Bitmap.createBitmap(TARGET_W, TARGET_H, Bitmap.Config.ARGB_8888)
                        dstBitmap = dBmp
                        canvas = Canvas(dBmp)
                        dstCanvas = canvas
                    }

                    val src = cropRect ?: Rect(0, 0, screenWidth, screenHeight)
                    val dst = Rect(0, 0, TARGET_W, TARGET_H)
                    canvas?.drawBitmap(sBmp, src, dst, null)
                    dBmp.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    image.close()
                }

                if (outBitmap == null) {
                    debugStatus = "失败: Bitmap 拷贝为空"
                    return@scheduleAtFixedRate
                }

                delivered = main.post {
                    try {
                        if (owner == generation && UltraEngine.peek() === activeEngine && activeEngine.started()) {
                            activeEngine.map(UltraEngine.BitmapWrapper(outBitmap, frameTime))
                            framesSent++
                            debugStatus = "正常推流中！已发送 $framesSent 帧"
                        } else {
                            UltraMapBuffers.release(outBitmap)
                            debugStatus = "丢弃: 主线程回调时 engine 已停止"
                        }
                    } finally {
                        pending.set(false)
                    }
                }
                if (!delivered) UltraMapBuffers.release(outBitmap)
            } catch (e: Exception) {
                debugStatus = "异常: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                if (!delivered) pending.set(false)
            }
        }, 0, 10, TimeUnit.MILLISECONDS)
    }

    @JvmStatic
    @Synchronized
    fun stop() {
        generation++
        task?.cancel(false)
        task = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        srcBitmap?.recycle()
        srcBitmap = null
        dstBitmap?.recycle()
        dstBitmap = null
        dstCanvas = null
        debugStatus = "已停止"
    }
}
