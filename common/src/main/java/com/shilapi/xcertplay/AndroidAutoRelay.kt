package com.shilapi.xcertplay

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
import com.heavendoor.ultralab.UltraPerformanceBudget
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 捕获 Android Auto 画面（MediaProjection），缩放/裁剪为 1920x720 后，
 * 直接喂给 OP-Ultra 的 UltraEngine 仪表盘通道。
 */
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

    // 复用临时画布与目标 Bitmap，避免每帧频繁申请内存导致卡顿
    private var srcBitmap: Bitmap? = null
    private var dstBitmap: Bitmap? = null
    private var dstCanvas: Canvas? = null

    // 裁剪区域（默认取整个屏幕；后续可按你的 P7 分屏位置微调）
    @Volatile var cropRect: Rect? = null

    @JvmStatic
    @Synchronized
    fun start(
        projection: MediaProjection,
        screenWidth: Int,
        screenHeight: Int,
        screenDpi: Int
    ) {
        stop()
        // 先暂停原 CarPlay 的地图中继，避免两边抢画面
        UltraMapRelay.pause()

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
            worker
        )

        val owner = ++generation
        lastCaptureAt = 0L

        task = worker.scheduleAtFixedRate({
            val now = SystemClock.elapsedRealtime()
            if (now - lastCaptureAt < UltraPerformanceBudget.captureIntervalMs()) return@scheduleAtFixedRate
            if (!pending.compareAndSet(false, true)) return@scheduleAtFixedRate

            var delivered = false
            try {
                val engine = UltraEngine.peek() ?: return@scheduleAtFixedRate
                if (!engine.started() || !engine.ultraMode() || owner != generation) return@scheduleAtFixedRate

                val image = reader.acquireLatestImage() ?: return@scheduleAtFixedRate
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
                    // 给 UltraEngine 传副本，避免被主线程异步绘制时覆盖或提前回收
                    dBmp.copy(Bitmap.Config.ARGB_8888, false)
                } finally {
                    image.close()
                }

                if (outBitmap == null) return@scheduleAtFixedRate

                delivered = main.post {
                    try {
                        if (owner == generation && UltraEngine.peek() === engine && engine.started()) {
                            engine.map(UltraEngine.BitmapWrapper(outBitmap, frameTime))
                        } else {
                            UltraMapBuffers.release(outBitmap)
                        }
                    } finally {
                        pending.set(false)
                    }
                }
                if (!delivered) UltraMapBuffers.release(outBitmap)
            } catch (_: Exception) {
                // 单帧失败直接跳过，不中断定时任务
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
    }
}
