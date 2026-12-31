package com.shaozhuoru.rspeed

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * CameraX ImageProxy（RGBA_8888）→ OpenCV Mat / 显示 Bitmap 的公共转换。
 * 供车速跟踪（car）与跑圈计时（lap）两个功能复用。
 */
object FrameConverter {

    /** ImageProxy(RGBA_8888) → CV_8UC4 Mat（正确处理 rowStride 填充） */
    fun toRgbaMat(image: ImageProxy): Mat {
        val w = image.width
        val h = image.height
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val mat = Mat(h, w, CvType.CV_8UC4)
        val rowBytes = ByteArray(rowStride)
        for (r in 0 until h) {
            buf.position(r * rowStride)
            buf.get(rowBytes, 0, min(rowStride, w * 4))
            mat.put(r, 0, rowBytes, 0, w * 4)
        }
        return mat
    }

    /** RGBA Mat → 单通道灰度 Mat */
    fun toGray(rgba: Mat): Mat {
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        return gray
    }

    /**
     * 按 rotationDegrees（ImageInfo 给出的"顺时针旋转到目标方向"角度）旋转 RGBA Mat。
     * src 会被释放，返回新的 Mat（角度为 0/非法值时原样返回 src）。
     */
    fun rotateRgba(rgba: Mat, rotationDegrees: Int): Mat {
        val code = when (rotationDegrees) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return rgba
        }
        val dst = Mat()
        Core.rotate(rgba, dst, code)
        rgba.release()
        return dst
    }

    /**
     * 最长边缩到 640 并转为显示用 Bitmap。
     * BGRA 字节序与 Bitmap ARGB_8888 的小端内存布局一致，可直接 copyPixelsFromBuffer。
     */
    fun toDisplayBitmap(rgba: Mat, w: Int, h: Int): Bitmap {
        val scale = 640.0 / maxOf(w, h)
        val sw = max(1, (w * scale).toInt())
        val sh = max(1, (h * scale).toInt())
        val small = Mat()
        Imgproc.resize(rgba, small, Size(sw.toDouble(), sh.toDouble()))
        val bgra = Mat()
        Imgproc.cvtColor(small, bgra, Imgproc.COLOR_RGBA2BGRA)
        val bytes = ByteArray(sw * sh * 4)
        bgra.get(0, 0, bytes)
        small.release()
        bgra.release()
        val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        return bmp
    }
}