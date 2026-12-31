package com.shaozhuoru.rspeed.mag

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.shaozhuoru.rspeed.R
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 马达磁力计：用手机磁力计传感器对比不同玩具车马达的磁性强度。
 *
 * 原理：地球磁场（约 25~65 µT）始终存在。先在马达远离手机时记录一个
 * "环境基准"磁场矢量；之后马达靠近手机，测得矢量 B 与基准矢量之差
 * |B − baseline| 即为马达自身磁场强度（µT），与手机朝向无关地被扣除
 * 地磁场（前提是记录基准后手机保持不动）。
 *
 * 注意：检测时马达必须没通电、静止状态（永久磁钢的磁性）。
 * 传感器回调在主线程，所有状态只在主线程访问，无并发问题。
 */
class MagnetFragment : Fragment(), SensorEventListener {

    companion object {
        const val BASELINE_SAMPLES = 25   // 基准采集样本数（SENSOR_DELAY_UI ≈ 1.5 秒）
        const val BAR_MAX_UT = 1000.0     // 强度条满量程（µT），超出按满格显示
        const val EMA_ALPHA = 0.3         // 平滑系数
    }

    private lateinit var tvValue: TextView
    private lateinit var bar: ProgressBar
    private lateinit var tvRaw: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnBaseline: Button
    private lateinit var btnReset: Button

    private var sensorManager: SensorManager? = null
    private var sensor: Sensor? = null
    private var listening = false

    /** 环境基准磁场矢量 [x,y,z]（µT）；null = 未记录 */
    private var baseline: DoubleArray? = null
    private var recording = false
    private var recN = 0
    private var recX = 0.0
    private var recY = 0.0
    private var recZ = 0.0
    private var ema = Double.NaN

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_mag, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        tvValue = view.findViewById(R.id.tvValue)
        bar = view.findViewById(R.id.magBar)
        tvRaw = view.findViewById(R.id.tvRaw)
        tvStatus = view.findViewById(R.id.tvStatus)
        btnBaseline = view.findViewById(R.id.btnBaseline)
        btnReset = view.findViewById(R.id.btnReset)

        sensorManager = requireContext().getSystemService(android.content.Context.SENSOR_SERVICE) as? SensorManager
        sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

        btnBaseline.setOnClickListener { startBaseline() }
        btnReset.setOnClickListener { clearBaseline() }

        if (sensor == null) {
            tvStatus.text = getString(R.string.mag_no_sensor)
            btnBaseline.isEnabled = false
            btnReset.isEnabled = false
        } else {
            tvStatus.text = getString(R.string.mag_hint_status)
        }
    }

    override fun onResume() {
        super.onResume()
        val s = sensor ?: return
        if (!listening) {
            sensorManager?.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
            listening = true
        }
    }

    override fun onPause() {
        if (listening) {
            sensorManager?.unregisterListener(this)
            listening = false
        }
        super.onPause()
    }

    // ---------------- 按钮 ----------------

    private fun startBaseline() {
        if (sensor == null) return
        baseline = null
        ema = Double.NaN
        recording = true
        recN = 0
        recX = 0.0; recY = 0.0; recZ = 0.0
        tvValue.text = getString(R.string.mag_value_na)
        bar.progress = 0
        tvRaw.text = getString(R.string.mag_raw_na)
        tvStatus.text = getString(R.string.mag_recording)
        btnBaseline.isEnabled = false
    }

    private fun clearBaseline() {
        baseline = null
        recording = false
        ema = Double.NaN
        tvValue.text = getString(R.string.mag_value_na)
        bar.progress = 0
        tvRaw.text = getString(R.string.mag_raw_na)
        tvStatus.text = getString(R.string.mag_baseline_cleared)
        btnBaseline.isEnabled = true
    }

    // ---------------- 传感器 ----------------

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_MAGNETIC_FIELD || event.values.size < 3) return
        val x = event.values[0].toDouble()
        val y = event.values[1].toDouble()
        val z = event.values[2].toDouble()

        if (recording) {
            recX += x; recY += y; recZ += z; recN += 1
            if (recN >= BASELINE_SAMPLES) {
                recording = false
                baseline = doubleArrayOf(recX / recN, recY / recN, recZ / recN)
                val raw = sqrt(recX * recX + recY * recY + recZ * recZ) / recN
                tvStatus.text = getString(R.string.mag_baseline_done, raw)
                btnBaseline.isEnabled = true
                tvValue.text = getString(R.string.mag_value_na)
            }
            return
        }

        val b = baseline ?: return
        val dx = x - b[0]
        val dy = y - b[1]
        val dz = z - b[2]
        val diff = sqrt(dx * dx + dy * dy + dz * dz)
        ema = if (ema.isNaN()) diff else ema + EMA_ALPHA * (diff - ema)

        val v = ema
        tvValue.text = getString(R.string.mag_value_fmt, v)
        bar.progress = min(v, BAR_MAX_UT).toInt()
        tvRaw.text = getString(R.string.mag_raw_fmt, sqrt(x * x + y * y + z * z))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // 忽略精度变化
    }
}