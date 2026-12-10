package com.guideeye.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.guideeye.app.R
import com.guideeye.app.usb.UsbDistanceController
import com.guideeye.app.usb.TofGridFrame
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** USB JPEG is an input adapter; detector accepts Bitmap so future frame sources can reuse it. */
class ExternalVisionController(context: Context, private val status: (Int) -> Unit,
    private val result: (Bitmap,List<Detection>,Long) -> Unit = { bitmap,_,_ -> bitmap.recycle() },
    private val onGrid: (TofGridFrame?) -> Unit = {},
    private val onDetections: (List<Detection>,Long) -> Unit = { _,_ -> },
    private val onTracks: (List<TwoStageObjectTracker.TrackedDetection>,Long) -> Unit = { _,_ -> },
    private val onGridStatus: (Int, String?) -> Unit = { _, _ -> }) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var generation = 0
    private var detector: YoloXDetector? = null
    private val tracker = TwoStageObjectTracker()
    private var trackerGeneration = -1
    private var latest: Pair<Long,List<Detection>>? = null
    private var closed = false
    private var usbVideoEnabled = true
    private val usb = UsbDistanceController(context, { code ->
        if (code != R.string.usb_receiving) { generation++; latest = null }
        status(code)
    }, {}, { bytes, received ->
        if (usbVideoEnabled) acceptJpeg(bytes, received)
    }, grid = onGrid, gridStatus = onGridStatus)

    internal fun setUsbVideoEnabled(enabled: Boolean) {
        if (usbVideoEnabled == enabled) return
        usbVideoEnabled = enabled
        generation++
        latest = null
    }

    fun start() { usb.start() }
    fun connect() { generation++;latest=null;usb.connect() }
    val isConnected get() = usb.isConnected
    fun central(now: Long=SystemClock.elapsedRealtime()): Detection? =
        latest?.takeIf { now-it.first in 0..2000 }?.let { DetectionRules.central(it.second) }
    fun hasFreshFrame(now: Long=SystemClock.elapsedRealtime()): Boolean = latest?.let { now-it.first in 0..2000 } == true

    fun acceptJpeg(bytes: ByteArray, received: Long, respectExif: Boolean = false,
                   useFusionAspect: Boolean = !respectExif) {
        if (closed || !busy.compareAndSet(false,true)) return
        val token=generation
        worker.execute {
            var decoded: Bitmap? = null
            try {
                val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                require(bounds.outWidth in 1..1280 && bounds.outHeight in 1..1280)
                var bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: error("Invalid JPEG")
                decoded=bitmap
                if (respectExif) {
                    val orientation = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                        .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
                    val degrees = when (orientation) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                    if (degrees != 0f) {
                        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                            android.graphics.Matrix().apply { postRotate(degrees) }, true)
                        if (rotated !== bitmap) bitmap.recycle()
                        bitmap = rotated
                        decoded = bitmap
                    }
                } else {
                    // Fixed physical mounting of the USB glasses camera.
                    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                        android.graphics.Matrix().apply { postRotate(90f); postScale(-1f, 1f) }, true)
                    if (rotated !== bitmap) bitmap.recycle()
                    bitmap = rotated
                    decoded = bitmap
                    // Center crop to landscape 4:3 without stretching pixels.
                    val cropWidth = minOf(bitmap.width, bitmap.height * 4 / 3).coerceAtLeast(1)
                    val cropHeight = minOf(bitmap.height, cropWidth * 3 / 4).coerceAtLeast(1)
                    val cropped = Bitmap.createBitmap(bitmap,
                        (bitmap.width - cropWidth) / 2, (bitmap.height - cropHeight) / 2,
                        cropWidth, cropHeight)
                    if (cropped !== bitmap) bitmap.recycle()
                    bitmap = cropped
                    decoded = bitmap
                }
                if (useFusionAspect) {
                    // ToF projection and the fused detector both use a centered 2:1 image.
                    val cropHeight = minOf(bitmap.height, bitmap.width / 2)
                    require(cropHeight > 0)
                    val cropWidth = cropHeight * 2
                    val cropped = Bitmap.createBitmap(bitmap,
                        (bitmap.width - cropWidth) / 2,
                        (bitmap.height - cropHeight) / 2,
                        cropWidth, cropHeight)
                    if (cropped !== bitmap) bitmap.recycle()
                    bitmap = cropped
                    decoded = bitmap
                }
                val frame = bitmap
                val start=SystemClock.elapsedRealtime()
                val engine=detector ?: YoloXDetector(app).also { detector=it }
                val detections=engine.detect(bitmap)
                if (trackerGeneration != token) { tracker.reset(); trackerGeneration = token }
                val tracked = tracker.update(detections)
                val elapsed=SystemClock.elapsedRealtime()-start
                main.post {
                    if(!closed && token==generation) {
                        latest=received to detections
                        onDetections(detections, received)
                        onTracks(tracked, received)
                        status(R.string.external_vision_ready)
                        result(frame,detections,elapsed)
                    } else frame.recycle()
                }
            } catch (_: Exception) {
                decoded?.recycle()
                main.post { if(!closed && token==generation) { latest=null;status(R.string.external_vision_error) } }
            } finally { busy.set(false) }
        }
    }
    fun stop() { generation++;latest=null;usb.stop() }
    fun close() {
        closed=true;stop()
        worker.execute { detector?.close();detector=null }
        worker.shutdown()
    }
}
