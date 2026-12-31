package com.shaozhuoru.rspeed.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * 显示相机分析帧，并处理两类交互（坐标均为“分析图像像素坐标”）：
 *  - CALIBRATE 模式：拖动画一条直线（校准距离）
 *  - PICK 模式：点击选择跟踪目标（玩具车）
 * 跟踪框 / 校准线由外部通过 setTrackBox / commitCalibrationLine 设置。
 */
class CameraSurfaceView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class Mode { NORMAL, CALIBRATE, PICK }

    var mode: Mode = Mode.NORMAL

    var onCalibrationLinePicked: ((p1: DoubleArray, p2: DoubleArray) -> Unit)? = null
    var onTargetPicked: ((x: Double, y: Double) -> Unit)? = null

    @Volatile private var imgW = 1280
    @Volatile private var imgH = 720
    @Volatile private var frame: Bitmap? = null
    @Volatile private var calLine: FloatArray? = null
    @Volatile private var draftLine: FloatArray? = null
    @Volatile private var trackBox: RectF? = null

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val calPaint = Paint().apply { color = Color.GREEN; strokeWidth = 6f }
    private val draftPaint = Paint().apply { color = Color.YELLOW; strokeWidth = 6f }
    private val boxPaint = Paint().apply {
        color = Color.CYAN; strokeWidth = 5f; style = Paint.Style.STROKE
    }

    private var dragStart: FloatArray? = null

    fun updateFrame(bmp: Bitmap, w: Int, h: Int) {
        frame = bmp
        imgW = w
        imgH = h
        postInvalidateOnAnimation()
    }

    fun commitCalibrationLine(p1: DoubleArray, p2: DoubleArray) {
        calLine = floatArrayOf(
            p1[0].toFloat(), p1[1].toFloat(),
            p2[0].toFloat(), p2[1].toFloat()
        )
        invalidate()
    }

    fun setTrackBox(cx: Float, cy: Float, w: Float, h: Float) {
        trackBox = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        postInvalidateOnAnimation()
    }

    fun clearTrackBox() {
        trackBox = null
        postInvalidateOnAnimation()
    }

    private fun viewScale(): Float =
        if (imgW > 0 && imgH > 0 && width > 0 && height > 0)
            min(width.toFloat() / imgW, height.toFloat() / imgH)
        else 0f

    private fun offX(): Float = (width - imgW * viewScale()) / 2f
    private fun offY(): Float = (height - imgH * viewScale()) / 2f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val s = viewScale()
        if (s <= 0f) return
        val ox = offX()
        val oy = offY()

        frame?.let {
            canvas.drawBitmap(it, null, RectF(ox, oy, ox + imgW * s, oy + imgH * s), bmpPaint)
        }
        calLine?.let { drawMappedLine(canvas, it, calPaint, s, ox, oy) }
        draftLine?.let { drawMappedLine(canvas, it, draftPaint, s, ox, oy) }
        trackBox?.let {
            canvas.drawRect(
                it.left * s + ox, it.top * s + oy,
                it.right * s + ox, it.bottom * s + oy,
                boxPaint
            )
        }
    }

    private fun drawMappedLine(
        canvas: Canvas, l: FloatArray, paint: Paint, s: Float, ox: Float, oy: Float
    ) {
        canvas.drawLine(l[0] * s + ox, l[1] * s + oy, l[2] * s + ox, l[3] * s + oy, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = viewScale()
        if (s <= 0f) return false
        val ix = (event.x - offX()) / s
        val iy = (event.y - offY()) / s
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (mode == Mode.CALIBRATE) {
                    dragStart = floatArrayOf(ix.toFloat(), iy.toFloat())
                    draftLine = floatArrayOf(ix.toFloat(), iy.toFloat(), ix.toFloat(), iy.toFloat())
                    return true
                }
                if (mode == Mode.PICK) {
                    onTargetPicked?.invoke(ix.toDouble(), iy.toDouble())
                    mode = Mode.NORMAL
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.CALIBRATE && dragStart != null) {
                    val d = dragStart!!
                    draftLine = floatArrayOf(d[0], d[1], ix.toFloat(), iy.toFloat())
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (mode == Mode.CALIBRATE && dragStart != null) {
                    val p1 = dragStart!!
                    val p2 = floatArrayOf(ix.toFloat(), iy.toFloat())
                    dragStart = null
                    draftLine = null
                    val len = hypot((p2[0] - p1[0]).toDouble(), (p2[1] - p1[1]).toDouble())
                    if (len > 20) {
                        onCalibrationLinePicked?.invoke(
                            doubleArrayOf(p1[0].toDouble(), p1[1].toDouble()),
                            doubleArrayOf(p2[0].toDouble(), p2[1].toDouble())
                        )
                    } else {
                        invalidate()
                    }
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }
}