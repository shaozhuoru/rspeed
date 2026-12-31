package com.shaozhuoru.rspeed.car

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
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
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 玩具车车速估算：
 *  1. 校准：在画面中拖一条线，对应该地面上已知的实际距离 → 得到 像素/米 比例；
 *  2. 测速：点击玩具车锁定目标，用 OpenCV 模板匹配逐帧跟踪，
 *     在约 0.8 秒滑动窗口内计算位移 → 像素速度 → 除以比例得到 m/s。
 *
 * 相机在 onResume 绑定、onPause 解绑（同一时刻只有一个页面占用摄像头）。
 */
class CarFragment : Fragment() {

    private lateinit var surfaceView: CameraSurfaceView
    private lateinit var tvStatus: TextView
    private lateinit var tvSpeed: TextView

    private var executor: ExecutorService? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    // ---- 校准 ----
    @Volatile private var scalePxPerM = 0.0
    @Volatile private var calibrated = false

    // ---- 跟踪状态（仅在 analyzer 线程访问）----
    private var template: Mat? = null
    private var lastCenter: DoubleArray? = null
    private var tracking = false
    private var lost = false
    private val histT = ArrayList<Long>()
    private val histX = ArrayList<Double>()
    private val histY = ArrayList<Double>()
    private var velX = 0.0          // 目标速度估计（像素/秒，EMA），用于自适应搜索窗与丢失外推
    private var velY = 0.0
    private var missCount = 0       // 连续匹配失败帧数
    private var lastGoodT = 0L      // 最近一次匹配成功时刻

    // ---- UI 线程 → analyzer 线程 ----
    @Volatile private var pendingLock: DoubleArray? = null
    @Volatile private var pendingStop = false

    @Volatile private var smoothedMs = Double.NaN
    private var lastUiFrame = 0L
    private var lastUiSpeed = 0L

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
    ): View = inflater.inflate(R.layout.fragment_car, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        surfaceView = view.findViewById(R.id.cameraSurface)
        tvStatus = view.findViewById(R.id.tvStatus)
        tvSpeed = view.findViewById(R.id.tvSpeed)

        surfaceView.onCalibrationLinePicked = { p1, p2 -> askDistance(p1, p2) }
        surfaceView.onTargetPicked = { x, y -> pendingLock = doubleArrayOf(x, y) }

        view.findViewById<Button>(R.id.btnCalibrate).setOnClickListener {
            surfaceView.mode = CameraSurfaceView.Mode.CALIBRATE
            tvStatus.text = getString(R.string.car_cal_hint)
        }
        view.findViewById<Button>(R.id.btnLock).setOnClickListener {
            if (!calibrated) {
                Toast.makeText(requireContext(), R.string.car_need_cal, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            surfaceView.mode = CameraSurfaceView.Mode.PICK
            tvStatus.text = getString(R.string.car_pick_hint)
        }
        view.findViewById<Button>(R.id.btnStop).setOnClickListener {
            pendingStop = true
        }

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
        // 有权限时由 onResume 负责绑定相机
    }

    override fun onResume() {
        super.onResume()
        val a = analysis
        if (a != null) {
            // 让 rotationDegrees 对应设备实际朝向，帧才能被旋转成正向画面
            a.setTargetRotation(requireView().display.rotation)
            if (hasCameraPermission()) bindCamera()
        }
    }

    override fun onPause() {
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

    // ---------------- 校准 ----------------

    private fun askDistance(p1: DoubleArray, p2: DoubleArray) {
        val pxLen = hypot(p2[0] - p1[0], p2[1] - p1[1])
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("1.0")
            selectAll()
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.car_cal_title)
            .setMessage(R.string.car_cal_msg)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val meters = input.text.toString().toDoubleOrNull()
                if (meters != null && meters > 0.01 && pxLen > 0) {
                    scalePxPerM = pxLen / meters
                    calibrated = true
                    surfaceView.commitCalibrationLine(p1, p2)
                    surfaceView.mode = CameraSurfaceView.Mode.NORMAL
                    tvStatus.text = getString(R.string.car_cal_done, scalePxPerM)
                } else {
                    Toast.makeText(requireContext(), R.string.car_cal_invalid, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------- 图像分析 ----------------

    private fun analyze(image: ImageProxy) {
        var mat: Mat? = null
        var gray: Mat? = null
        try {
            // ImageAnalysis 输出为传感器方向，按 rotationDegrees 顺时针旋转到屏幕方向，
            // 之后显示、画线、跟踪都在同一（正向）坐标系中
            mat = FrameConverter.rotateRgba(
                FrameConverter.toRgbaMat(image), image.imageInfo.rotationDegrees
            )
            val w = mat.cols()
            val h = mat.rows()
            if (w <= 0 || h <= 0) return

            gray = FrameConverter.toGray(mat)

            handlePending(gray!!, w, h)

            if (tracking && template != null && lastCenter != null && !pendingStop) {
                updateTracking(gray!!, w, h)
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

    private fun handlePending(gray: Mat, w: Int, h: Int) {
        if (pendingStop) {
            pendingStop = false
            stopTrackingInternal()
        }
        val lock = pendingLock ?: return
        pendingLock = null

        releaseTemplate()
        val side = (min(w, h) * 0.12).toInt().coerceIn(48, 200)
        val x0 = (lock[0] - side / 2.0).toInt().coerceIn(0, max(0, w - side))
        val y0 = (lock[1] - side / 2.0).toInt().coerceIn(0, max(0, h - side))
        val roi = Mat(gray, Rect(x0, y0, side, side))
        template = roi.clone()
        roi.release()
        lastCenter = doubleArrayOf(x0 + side / 2.0, y0 + side / 2.0)
        tracking = true
        lost = false
        smoothedMs = Double.NaN
        histT.clear(); histX.clear(); histY.clear()
        velX = 0.0; velY = 0.0
        missCount = 0
        lastGoodT = System.currentTimeMillis()

        surfaceView.post {
            tvStatus.text = getString(R.string.car_tracking)
            tvSpeed.text = getString(R.string.car_speed_na)
        }
    }

    private fun stopTrackingInternal() {
        tracking = false
        releaseTemplate()
        smoothedMs = Double.NaN
        missCount = 0
        velX = 0.0; velY = 0.0
        surfaceView.post {
            surfaceView.clearTrackBox()
            tvStatus.text = getString(R.string.car_stopped)
            tvSpeed.text = getString(R.string.car_speed_na)
        }
    }

    private fun releaseTemplate() {
        template?.release()
        template = null
        lastCenter = null
    }

    private fun updateTracking(gray: Mat, w: Int, h: Int) {
        val templ = template ?: return
        val center = lastCenter ?: return
        val tw = templ.cols().toInt()
        val th = templ.rows().toInt()

        // 搜索窗随目标速度自适应扩大：车越快，帧间位移越大
        val speed = hypot(velX, velY)
        val search = (150 + 0.25 * speed).toInt().coerceIn(150, 380)
        val x0 = (center[0] - tw / 2.0 - search).toInt().coerceIn(0, max(0, w - 1))
        val y0 = (center[1] - th / 2.0 - search).toInt().coerceIn(0, max(0, h - 1))
        val x1 = (center[0] + tw / 2.0 + search).toInt().coerceIn(x0 + tw, w)
        val y1 = (center[1] + th / 2.0 + search).toInt().coerceIn(y0 + th, h)
        val rw = x1 - x0
        val rh = y1 - y0
        if (rw <= tw || rh <= th) {
            markLost()
            return
        }

        val searchMat = Mat(gray, Rect(x0, y0, rw, rh))
        val result = Mat()
        Imgproc.matchTemplate(searchMat, templ, result, Imgproc.TM_CCOEFF_NORMED)
        searchMat.release()

        val res64 = Mat()
        result.convertTo(res64, CvType.CV_64F)
        result.release()
        val rows = res64.rows().toInt()
        val cols = res64.cols().toInt()
        val data = DoubleArray(rows * cols)
        res64.get(0, 0, data)
        res64.release()

        var maxVal = -2.0
        var mx = 0
        var my = 0
        var i = 0
        for (yy in 0 until rows) {
            for (xx in 0 until cols) {
                val v = data[i++]
                if (v > maxVal) {
                    maxVal = v
                    mx = xx
                    my = yy
                }
            }
        }

        if (maxVal < TM_MIN_SCORE) {
            missCount += 1
            if (missCount > MISS_LIMIT) {
                markLost()
                return
            }
            // 快速移动/运动模糊导致的短暂匹配失败：按最近速度外推中心，
            // 让搜索窗跟着车走，而不是停在原地等丢
            val nowT = System.currentTimeMillis()
            val dtPred = min((nowT - lastGoodT) / 1000.0, 0.25)
            lastCenter = doubleArrayOf(
                center[0] + velX * dtPred,
                center[1] + velY * dtPred
            )
            lastGoodT = nowT
            return
        }
        missCount = 0
        lastGoodT = System.currentTimeMillis()
        if (lost) {
            lost = false
            surfaceView.post { tvStatus.text = getString(R.string.car_tracking) }
        }

        val nx = x0 + mx + tw / 2.0
        val ny = y0 + my + th / 2.0
        val t = System.currentTimeMillis()
        histT.add(t); histX.add(nx); histY.add(ny)
        while (histT.size > 2 && t - histT[0] > 800) {
            histT.removeAt(0); histX.removeAt(0); histY.removeAt(0)
        }
        lastCenter = doubleArrayOf(nx, ny)
        surfaceView.setTrackBox(nx.toFloat(), ny.toFloat(), tw.toFloat(), th.toFloat())

        if (histT.size >= 2) {
            val dt = (histT[histT.size - 1] - histT[0]) / 1000.0
            if (dt >= 0.05) {
                // 更新速度估计（EMA）：供自适应搜索窗与丢失外推使用
                val vx = (histX[histX.size - 1] - histX[0]) / dt
                val vy = (histY[histY.size - 1] - histY[0]) / dt
                velX = if (velX == 0.0) vx else 0.5 * velX + 0.5 * vx
                velY = if (velY == 0.0) vy else 0.5 * velY + 0.5 * vy
            }
            if (dt >= 0.25) {
                val dist = hypot(
                    histX[histX.size - 1] - histX[0],
                    histY[histY.size - 1] - histY[0]
                )
                val pxPerS = dist / dt
                if (calibrated && scalePxPerM > 0) {
                    val ms = pxPerS / scalePxPerM
                    smoothedMs = if (smoothedMs.isNaN()) ms else 0.6 * smoothedMs + 0.4 * ms
                    val now = System.currentTimeMillis()
                    if (now - lastUiSpeed >= 200) {
                        lastUiSpeed = now
                        val v = smoothedMs
                        surfaceView.post {
                            tvSpeed.text = getString(R.string.car_speed_fmt, v, v * 3.6)
                        }
                    }
                }
            }
        }
    }

    private fun markLost() {
        if (!lost) {
            lost = true
            surfaceView.post { tvStatus.text = getString(R.string.car_lost) }
        }
    }

    override fun onDestroyView() {
        pendingStop = true
        val ex = executor
        executor = null
        if (ex != null) {
            // 先排队释放任务（等当前帧处理完），再关闭线程池，避免释放仍被使用的 Mat
            ex.execute {
                template?.release()
                template = null
            }
            ex.shutdown()
        }
        super.onDestroyView()
    }

    companion object {
        private const val TM_MIN_SCORE = 0.20  // 模板匹配阈值（降低以减少运动模糊导致的丢标）
        private const val MISS_LIMIT = 8       // 容忍的连续匹配失败帧数，超出才判丢失
    }
}