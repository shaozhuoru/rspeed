package com.shaozhuoru.rspeed.motor

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.shaozhuoru.rspeed.R
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 通过麦克风采集马达转动声音，FFT 识别基频，换算转速：
 *   RPM = 60 × f0 / N   （N = 每转声音脉冲数，可在界面设置）
 *
 * 采集线程带看门狗与输入电平显示：若麦克风无数据（被系统隐私开关拦截、
 * 被其他应用占用、设备不支持所选采样率等），界面会直接给出提示。
 */
class MotorFragment : Fragment() {

    private lateinit var spectrumView: SpectrumView
    private lateinit var tvFreq: TextView
    private lateinit var tvRpm: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button

    @Volatile private var running = false
    private var worker: Thread? = null

    /** 最近一次收到音频数据的时间；看门狗由 UI 线程驱动，读取卡住时也能提示 */
    @Volatile private var lastDataMs = 0L

    private val watchdog = Handler(Looper.getMainLooper())
    private val watchdogTask = object : Runnable {
        override fun run() {
            if (running && System.currentTimeMillis() - lastDataMs > 3500) {
                postStatus("3 秒以上未收到音频数据：请检查系统麦克风隐私开关，或其他应用是否占用麦克风")
            }
            watchdog.postDelayed(this, 3000)
        }
    }

    @Volatile private var pulsesPerRev = 2
    @Volatile private var smoothEnabled = true
    @Volatile private var smoothedRpm = Double.NaN

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening() else tvStatus.text = getString(R.string.mic_denied)
        }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_motor, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        spectrumView = view.findViewById(R.id.spectrum)
        tvFreq = view.findViewById(R.id.tvFreq)
        tvRpm = view.findViewById(R.id.tvRpm)
        tvStatus = view.findViewById(R.id.tvStatus)
        btnStart = view.findViewById(R.id.btnStart)

        val spinner = view.findViewById<Spinner>(R.id.spinnerPulses)
        spinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            (1..8).map { it.toString() }
        )
        spinner.setSelection(1) // 默认 N = 2
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                pulsesPerRev = position + 1
                smoothedRpm = Double.NaN
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        view.findViewById<CheckBox>(R.id.cbSmooth).setOnCheckedChangeListener { _, checked ->
            smoothEnabled = checked
            smoothedRpm = Double.NaN
        }

        btnStart.setOnClickListener {
            if (running) {
                stopListening()
            } else if (hasMicPermission()) {
                startListening()
            } else {
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun startListening() {
        if (running) return
        running = true
        smoothedRpm = Double.NaN
        lastDataMs = System.currentTimeMillis()
        watchdog.postDelayed(watchdogTask, 3000)
        btnStart.text = getString(R.string.stop)
        tvStatus.text = getString(R.string.motor_listening)
        val t = Thread({
            try {
                runLoop()
            } catch (e: Throwable) {
                // 兜底：任何异常都显示在状态栏，而不是让线程静默死掉
                Log.e(TAG, "audio loop crashed", e)
                postStatus("采集异常：${e.javaClass.simpleName} ${e.message ?: ""}")
            }
        }, "motor-audio")
        worker = t
        t.start()
    }

    private fun stopListening() {
        running = false
        watchdog.removeCallbacks(watchdogTask)
        worker?.let { runCatching { it.join(1500) } }
        worker = null
        btnStart.text = getString(R.string.start)
        tvStatus.text = ""
    }

    /** 依次尝试的采样率：部分老设备/定制系统不支持 16 kHz */
    private val rateCandidates = intArrayOf(16000, 48000, 44100, 8000)

    /** 依次尝试采样率创建 AudioRecord，成功返回 (实例, 采样率) */
    private fun createRecord(): Pair<AudioRecord, Int>? {
        for (r in rateCandidates) {
            val minBuf = AudioRecord.getMinBufferSize(
                r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) continue
            val a = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, r,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, FFT_SIZE * 2)
                )
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord($r) create failed", e)
                null
            }
            if (a != null && a.state == AudioRecord.STATE_INITIALIZED) return a to r
            a?.release()
        }
        return null
    }

    private fun runLoop() {
        val created = createRecord()
        if (created == null) {
            postStatus("此设备不支持音频采集（所有采样率初始化失败）")
            return
        }
        var rec = created.first
        var rate = created.second
        Log.i(TAG, "audio started: rate=$rate")

        val samples = ShortArray(FFT_SIZE)
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val window = DoubleArray(FFT_SIZE) {
            0.5 - 0.5 * cos(2.0 * Math.PI * it / (FFT_SIZE - 1))
        }

        var zeroSince = System.currentTimeMillis()  // 最近一次收到数据的时间
        var blocking = false                        // 非阻塞读取长期无数据时切换为阻塞读取
        var recreated = false

        try {
            rec.startRecording()
            while (running) {
                var read = 0
                var readError = 0
                while (read < FFT_SIZE && running) {
                    val n = if (blocking) {
                        rec.read(samples, read, FFT_SIZE - read)
                    } else {
                        // 非阻塞读取：避免 read() 无限期卡死导致界面无任何反应
                        rec.read(samples, read, FFT_SIZE - read, AudioRecord.READ_NON_BLOCKING)
                    }
                    if (n > 0) {
                        read += n
                        lastDataMs = System.currentTimeMillis()
                        zeroSince = lastDataMs
                    } else if (n < 0) {
                        readError = n
                        break
                    } else {
                        // 部分设备对 READ_NON_BLOCKING 支持有缺陷（永远返回 0）：
                        // 持续 1.2 秒无数据则重建实例并改用阻塞读取兜底
                        if (!blocking && !recreated &&
                            System.currentTimeMillis() - zeroSince > 1200
                        ) {
                            val again = createRecord()
                            if (again != null) {
                                runCatching { rec.stop() }
                                rec.release()
                                rec = again.first
                                rate = again.second
                                rec.startRecording()
                                blocking = true
                                recreated = true
                                zeroSince = System.currentTimeMillis()
                                Log.i(TAG, "non-blocking read starved; switched to blocking, rate=$rate")
                            }
                        }
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
                if (readError < 0) {
                    Log.w(TAG, "audio read error: $readError")
                    postStatus("音频读取失败（错误码 $readError），已停止")
                    break
                }
                if (!running || read < FFT_SIZE) break

                // 输入电平（RMS，满幅 32768）
                var sumSq = 0.0
                for (i in 0 until FFT_SIZE) {
                    val v = samples[i].toDouble()
                    sumSq += v * v
                    re[i] = v * window[i]
                    im[i] = 0.0
                }
                val rms = sqrt(sumSq / FFT_SIZE)
                val level = when {
                    rms < 30.0 -> "无"
                    rms < 500.0 -> "低"
                    rms < 5000.0 -> "中"
                    else -> "高"
                }

                Fft.transform(re, im)

                val half = FFT_SIZE / 2
                val mags = DoubleArray(half)
                for (i in 0 until half) {
                    mags[i] = sqrt(re[i] * re[i] + im[i] * im[i])
                }

                // 静音门限：纯噪声/底噪不参与基频估计，避免显示乱跳的 RPM
                val freq = if (rms < 30.0) null else estimateFundamental(mags, rate)
                val rpm = if (freq != null && freq > 0) 60.0 * freq / pulsesPerRev else null
                val displayRpm = rpm?.let { r ->
                    if (!smoothEnabled) {
                        r
                    } else if (smoothedRpm.isNaN()) {
                        smoothedRpm = r
                        r
                    } else {
                        (0.65 * smoothedRpm + 0.35 * r).also { smoothedRpm = it }
                    }
                }

                val f = freq
                val d = displayRpm
                val rateHz = rate
                spectrumView.post {
                    spectrumView.magnitudes = mags
                    spectrumView.sampleRate = rateHz
                    spectrumView.peakFreqHz = f ?: 0.0
                    spectrumView.invalidate()
                    tvStatus.text = "正在测量… 电平：$level（RMS ${rms.toInt()}，$rateHz Hz）"
                    tvFreq.text = if (f != null)
                        getString(R.string.motor_freq_fmt, f) else getString(R.string.motor_freq_na)
                    tvRpm.text = if (d != null)
                        getString(R.string.motor_rpm_fmt, d) else getString(R.string.motor_rpm_na)
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            Log.i(TAG, "audio loop exited, running=$running")
        }
    }

    private fun postStatus(s: String) {
        spectrumView.post { tvStatus.text = s }
    }

    /**
     * 在 [MIN_FREQ_HZ, MAX_FREQ_HZ] 内寻找最强峰值，再考察其 1/2、1/3 分频候选，
     * 用谐波加权和选出真正的基频（避免把谐波当成基频）。
     * 返回基频 Hz，找不到返回 null。
     */
    private fun estimateFundamental(mags: DoubleArray, sampleRate: Int): Double? {
        val binHz = sampleRate.toDouble() / FFT_SIZE
        val minBin = max(1, (MIN_FREQ_HZ / binHz).toInt())
        val maxBin = min(mags.size - 2, (MAX_FREQ_HZ / binHz).toInt())
        if (maxBin <= minBin) return null

        var peakBin = -1
        var peakVal = 0.0
        for (b in minBin..maxBin) {
            if (mags[b] > peakVal) {
                peakVal = mags[b]
                peakBin = b
            }
        }
        if (peakBin < 0 || peakVal <= 0) return null

        fun bandMag(freqHz: Double): Double {
            if (freqHz < MIN_FREQ_HZ || freqHz > MAX_FREQ_HZ * 1.5) return 0.0
            val c = (freqHz / binHz).toInt()
            var sum = 0.0
            var cnt = 0
            var b = c - 1
            while (b <= c + 1) {
                if (b in minBin..maxBin) {
                    sum += mags[b]
                    cnt++
                }
                b++
            }
            return if (cnt > 0) sum / cnt else 0.0
        }

        val f0 = peakBin * binHz
        val candidates = ArrayList<Double>(3)
        candidates.add(f0)
        for (k in 2..3) {
            val f = f0 / k
            if (f >= MIN_FREQ_HZ) candidates.add(f)
        }

        var best = f0
        var bestScore = -1.0
        for (f in candidates) {
            val score = bandMag(f) + 0.7 * bandMag(2 * f) + 0.5 * bandMag(3 * f) + 0.3 * bandMag(4 * f)
            if (score > bestScore) {
                bestScore = score
                best = f
            }
        }
        return best
    }

    override fun onDestroyView() {
        stopListening()
        super.onDestroyView()
    }

    companion object {
        private const val TAG = "MotorAudio"
        const val FFT_SIZE = 4096
        const val MIN_FREQ_HZ = 80.0
        const val MAX_FREQ_HZ = 6000.0
    }
}