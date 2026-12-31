package com.shaozhuoru.rspeed.lap

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.shaozhuoru.rspeed.FrameConverter
import com.shaozhuoru.rspeed.R
import com.shaozhuoru.rspeed.car.CameraSurfaceView
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 玩具车跑圈计时：手机固定在跑道某一点上方，
 * 用户画一条检测线，程序用帧差法检测车辆越过检测线：
 *  - 第一次越线 → 第 1 圈开始计时；
 *  - 此后每次越线（死区 + 去抖动，防止车在线附近徘徊误判）→ 记一圈成绩；
 *  - 显示当前圈用时与累计总用时，最多计 99 圈。
 *
 * 相机在 onResume 绑定、onPause 解绑（同一时刻只有一个页面占用摄像头）。
 */
class LapFragment : Fragment() {

    companion object {
        const val MAX_LAPS = 99
        const val MIN_POINTS = 40          // 检测线内最少运动像素数
        const val HYST_PX = 15.0           // 迟滞带：质心距检测线垂直距离超过它才判定侧向（像素）
        const val DEBOUNCE_MS = 600L       // 两次越线最小间隔
        const val STRIP_WIDTH_PX = 60      // 检测线两侧遮罩带宽（像素）
        const val DIFF_THRESHOLD = 30.0    // 帧差二值化阈值
    }

    private lateinit var surfaceView: CameraSurfaceView
    private lateinit var tvLive: TextView
    private lateinit var tvTotal: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLapList: TextView
    private lateinit var btnStartPause: Button

    private var executor: ExecutorService? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    // ---- UI 线程 ↔ analyzer 线程（volatile 单值交换）----
    /** 检测线 [x1,y1,x2,y2]；不可变数组，UI 换线即换引用，analyzer 只读 */
    @Volatile private var line: DoubleArray? = null
    @Volatile private var armed = false          // 正在计时（含等待首越线阶段）
    @Volatile private var finished = false
    @Volatile private var crossings = 0          // 越线次数
    @Volatile private var t0 = 0L                // 第 1 圈开始时刻
    @Volatile private var lastCrossT = 0L        // 最近一次越线时刻
    @Volatile private var pausedAt = 0L
    @Volatile private var displayLapMs = 0L      // 当前圈显示用时
    @Volatile private var displayTotalMs = 0L    // 累计显示用时
    @Volatile private var completedCount = 0     // 已完成圈数 = crossings - 1

    @Volatile private var resetAll = false
    @Volatile private var resetPrev = false
    @Volatile private var resetGray = false   // 仅重置上一帧灰度（暂停恢复时用，保留 lastSide）

    // ---- analyzer 线程独占状态 ----
    private val lapsMs = ArrayList<Long>()
    private var prevGray: Mat? = null
    private var stripMask: Mat? = null
    private var maskLine: DoubleArray? = null
    private var kernel: Mat? = null
    private var lastSide = 0
    private var lastUiFrame = 0L

    private val ticker = Handler(Looper.getMainLooper())
    private val tickerTask = object : Runnable {
        override fun run() {
            if (armed && !finished && crossings > 0) {
                val now = System.currentTimeMillis()
                displayLapMs = now - lastCrossT
                displayTotalMs = now - t0
                postTimers()
            }
            ticker.postDelayed(this, 100)
        }
    }

    private val camPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    bindCamera()
                }
            } else {
                tvStatus.text = getString(R.string.cam_denied)
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_lap, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        surfaceView = view.findViewById(R.id.lapSurface)
        tvLive = view.findViewById(R.id.tvLive)
        tvTotal = view.findViewById(R.id.tvTotal)
        tvStatus = view.findViewById(R.id.tvStatus)
        tvLapList = view.findViewById(R.id.tvLapList)
        btnStartPause = view.findViewById(R.id.btnStartPause)

        surfaceView.onCalibrationLinePicked = { p1, p2 ->
            line = doubleArrayOf(p1[0], p1[1], p2[0], p2[1])
            surfaceView.commitCalibrationLine(p1, p2)
            surfaceView.mode = CameraSurfaceView.Mode.NORMAL
            resetPrev = true
            tvStatus.text = getString(R.string.lap_line_set)
        }

        view.findViewById<Button>(R.id.btnLine).setOnClickListener {
            if (armed) {
                Toast.makeText(requireContext(), R.string.lap_pause_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            surfaceView.mode = CameraSurfaceView.Mode.CALIBRATE
            tvStatus.text = getString(R.string.lap_line_hint)
        }

        btnStartPause.setOnClickListener { onStartPauseClicked() }
        view.findViewById<Button>(R.id.btnReset).setOnClickListener { onResetClicked() }

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(requireContext(), R.string.opencv_fail, Toast.LENGTH_LONG).show()
        }

        executor = Executors.newSingleThreadExecutor()
        analysis = ImageAnalysis.Builder()
            .setTargetResolution(android.util.Size(1280, 720))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis!!.setAnalyzer(executor!!, ::analyze)

        if (!hasCameraPermission()) {
            camPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        ticker.postDelayed(tickerTask, 100)
        val a = analysis
        if (a != null) {
            // 让 rotationDegrees 对应设备实际朝向，帧才能被旋转成正向画面
            a.setTargetRotation(requireView().display.rotation)
            if (hasCameraPermission()) bindCamera()
        }
    }

    override fun onPause() {
        ticker.removeCallbacks(tickerTask)
        // camera-core 1.3.x 无 unbind(LifecycleOwner)，解绑具体 UseCase
        analysis?.let { cameraProvider?.unbind(it) }
        super.onPause()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            val provider = try {
                future.get()
            } catch (e: Exception) {
                return@addListener
            }
            cameraProvider = provider
            val a = analysis ?: return@addListener
            provider.unbindAll()
            provider.bindToLifecycle(viewLifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, a)
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    // ---------------- 按钮逻辑（UI 线程，不直接碰 analyzer 状态）----------------

    private fun onStartPauseClicked() {
        if (armed) {
            // 暂停：冻结显示，记录暂停时刻，恢复时平移时间基准
            armed = false
            pausedAt = System.currentTimeMillis()
            btnStartPause.text = getString(R.string.lap_resume)
            tvStatus.text = getString(R.string.lap_paused)
            return
        }

        if (line == null) {
            Toast.makeText(requireContext(), R.string.lap_need_line, Toast.LENGTH_SHORT).show()
            return
        }

        if (crossings == 0 || finished) {
            // 全新开始（或完成后重开）：analyzer 线程负责清空成绩列表
            resetAll = true
            crossings = 0
            completedCount = 0
            finished = false
            tvLapList.text = ""
        } else {
            // 恢复：把暂停时长平移到计时基准上，保持已用时间连续；
            // 暂停期间 prevGray 已过期，重置之，避免第一帧全画面误判为运动
            val delta = System.currentTimeMillis() - pausedAt
            t0 += delta
            lastCrossT += delta
            resetGray = true
        }
        armed = true
        btnStartPause.text = getString(R.string.lap_pause)
        tvStatus.text = getString(R.string.lap_timing)
        postTimers()
    }

    private fun onResetClicked() {
        armed = false
        finished = false
        crossings = 0
        completedCount = 0
        resetAll = true
        btnStartPause.text = getString(R.string.lap_start)
        tvLapList.text = ""
        postTimers()
        tvStatus.text = getString(R.string.lap_reset_done)
    }

    // ---------------- 图像分析（analyzer 线程）----------------

    private fun analyze(image: ImageProxy) {
        var mat: Mat? = null
        var gray: Mat? = null
        try {
            // ImageAnalysis 输出为传感器方向，按 rotationDegrees 顺时针旋转到屏幕方向，
            // 之后显示、画线、检测都在同一（正向）坐标系中
            mat = FrameConverter.rotateRgba(
                FrameConverter.toRgbaMat(image), image.imageInfo.rotationDegrees
            )
            val w = mat.cols()
            val h = mat.rows()
            if (w <= 0 || h <= 0) return

            gray = FrameConverter.toGray(mat)

            handleResets()
            ensureMask(w, h)
            if (armed && !finished && stripMask != null) {
                detect(gray!!, w, h)
            }

            val now = System.currentTimeMillis()
            if (now - lastUiFrame >= 100) {
                lastUiFrame = now
                val bmp = FrameConverter.toDisplayBitmap(mat!!, w, h)
                surfaceView.updateFrame(bmp, w, h)
            }
        } catch (_: Exception) {
            // 单帧失败忽略，继续下一帧
        } finally {
            gray?.release()
            mat?.release()
            image.close()
        }
    }

    private fun handleResets() {
        if (resetAll) {
            resetAll = false
            lapsMs.clear()
            prevGray?.release()
            prevGray = null
            lastSide = 0
        }
        if (resetPrev) {
            resetPrev = false
            prevGray?.release()
            prevGray = null
            lastSide = 0
        }
        if (resetGray) {
            resetGray = false
            prevGray?.release()
            prevGray = null
        }
    }

    /** 按当前检测线构建（或重建）条带遮罩；遮罩只在 analyzer 线程创建/释放，无并发问题 */
    private fun ensureMask(w: Int, h: Int) {
        val l = line ?: return
        if (stripMask != null && maskLine === l) return
        if (kernel == null) {
            kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        }
        val newMask = Mat(h, w, CvType.CV_8UC1, Scalar(0.0))
        Imgproc.line(
            newMask, Point(l[0], l[1]), Point(l[2], l[3]),
            Scalar(255.0), STRIP_WIDTH_PX, Imgproc.LINE_8
        )
        stripMask?.release()
        stripMask = newMask
        maskLine = l
    }

    private fun detect(gray: Mat, w: Int, h: Int) {
        val mask = stripMask ?: return
        val l = line ?: return

        // 1) 与上一帧做差 → 二值化 → 开运算去噪 → 只保留检测线附近的运动
        val prev = prevGray
        val first = prev == null
        var cx = Double.NaN
        var cy = Double.NaN
        var found = false

        if (first) {
            prevGray = gray.clone()
        } else {
            val diff = Mat()
            Core.absdiff(gray, prev!!, diff)
            Imgproc.threshold(diff, diff, DIFF_THRESHOLD, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.morphologyEx(diff, diff, Imgproc.MORPH_OPEN, kernel!!)
            Core.bitwise_and(diff, diff, mask)

            if (Core.countNonZero(diff) >= MIN_POINTS) {
                val m = Imgproc.moments(diff)
                val m00 = m.get_m00()
                if (m00 > 1e-6) {
                    cx = m.get_m10() / m00
                    cy = m.get_m01() / m00
                    found = true
                }
            }
            diff.release()

            prev.release()
            prevGray = gray.clone()
        }

        if (found) handleCrossing(cx, cy, l)
    }

    private fun handleCrossing(cx: Double, cy: Double, l: DoubleArray) {
        if (!armed || finished) return
        val x1 = l[0]; val y1 = l[1]; val x2 = l[2]; val y2 = l[3]
        val dx = x2 - x1; val dy = y2 - y1
        val len = hypot(dx, dy)
        if (len <= 0) return

        // 质心到线的有符号垂直距离（二维叉积 / 线长），单位：像素
        val cross = dx * (cy - y1) - dy * (cx - x1)
        val perp = abs(cross) / len
        val side = when {
            perp < HYST_PX -> 0   // 迟滞带内：不判定侧向
            cross > 0 -> 1
            else -> -1
        }

        if (side == 0) {
            // 质心在线附近迟滞带内：保持上次侧向，防止抖动误翻转
            return
        }
        if (lastSide == 0) {
            // 首次获得明确侧向：仅武装（布防），不计越线
            lastSide = side
            return
        }
        if (side != lastSide) {
            // 侧向翻转且明显越过迟滞带 = 一次越线
            val t = System.currentTimeMillis()
            if (t - lastCrossT >= DEBOUNCE_MS) {
                onCrossing(t)
            }
            lastSide = side
        }
    }

    private fun onCrossing(t: Long) {
        val prevCross = lastCrossT
        crossings += 1
        completedCount = crossings - 1
        lastCrossT = t
        val completed = completedCount

        var lapMs = 0L
        if (crossings >= 2) {
            lapMs = t - prevCross
            lapsMs.add(lapMs)
        }

        if (completed >= MAX_LAPS) {
            // 第 99 圈完成：停止计时并冻结显示
            armed = false
            finished = true
            displayLapMs = lapMs
            displayTotalMs = t - t0
        } else {
            displayLapMs = lapMs
            displayTotalMs = t - t0
        }

        // 圈成绩列表文本（仅在 analyzer 线程构建，UI 只赋值）；每行附累计用时
        val sb = StringBuilder()
        var cumMs = 0L
        for ((i, v) in lapsMs.withIndex()) {
            cumMs += v
            sb.append(getString(R.string.lap_item_fmt, i + 1, v / 1000.0, cumMs / 1000.0)).append('\n')
        }
        val listText = sb.toString().trimEnd()
        val fin = finished
        val firstCross = crossings == 1

        surfaceView.post {
            tvLapList.text = listText
            if (fin) {
                tvLive.text = getString(R.string.lap_done_fmt, MAX_LAPS)
                tvTotal.text = formatMs(displayTotalMs)
                tvStatus.text = ""
                btnStartPause.text = getString(R.string.lap_start)
            } else if (firstCross) {
                tvStatus.text = getString(R.string.lap_first_cross)
            }
            postTimers()
        }
    }

    private fun postTimers() {
        val lap = displayLapMs
        val total = displayTotalMs
        val cur = crossings
        val done = completedCount
        val fin = finished
        surfaceView.post {
            if (fin) return@post
            if (cur == 0) {
                tvLive.text = getString(R.string.lap_waiting)
                tvTotal.text = getString(R.string.lap_total_zero)
            } else {
                tvLive.text = getString(R.string.lap_current_fmt, cur, formatMs(lap))
                tvTotal.text = getString(R.string.lap_total_fmt, formatMs(total), done)
            }
        }
    }

    private fun formatMs(ms: Long): String =
        "%02d:%02d.%03d".format(ms / 60000, (ms / 1000) % 60, ms % 1000)

    override fun onDestroyView() {
        ticker.removeCallbacks(tickerTask)
        val ex = executor
        executor = null
        if (ex != null) {
            // 先排队释放任务（等当前帧处理完），再关闭线程池，避免释放仍被使用的 Mat
            ex.execute {
                prevGray?.release()
                prevGray = null
                stripMask?.release()
                stripMask = null
                maskLine = null
                kernel?.release()
                kernel = null
            }
            ex.shutdown()
        }
        super.onDestroyView()
    }
}