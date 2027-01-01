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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

    /** 当前采集方案信息：看门狗提示与梯队进度保持一致，避免刷屏盖住方案切换 */
    @Volatile private var phaseIndex = 0
    @Volatile private var phaseLabel = ""
    @Volatile private var ladderDone = false

    private val watchdog = Handler(Looper.getMainLooper())
    private val watchdogTask = object : Runnable {
        override fun run() {
            val stale = System.currentTimeMillis() - lastDataMs
            if (running && !ladderDone && stale > 3500) {
                val where = if (phaseIndex > 0)
                    "方案 $phaseIndex/${strategies.size}（$phaseLabel）" else "音频采集"
                postStatus("${where}已 ${stale / 1000} 秒无数据【$BUILD_TAG】：请在手机管家/安全中心的隐私防护中为本应用放行麦克风（系统录音机正常则硬件无恙）")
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
        ladderDone = false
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

    /**
     * 音频采集方案梯队：不同 ROM/设备的音频管线可能对特定 AudioSource 或
     * 读取模式存在缺陷（表现为初始化成功但始终收不到数据）。逐一尝试，
     * 任一方案在超时前收到数据即进入正常采集；全部失败则给出排查提示。
     */
    private class Strategy(
        val source: Int,
        val rate: Int,
        val blocking: Boolean,
        val label: String
    )

    private val strategies = listOf(
        Strategy(MediaRecorder.AudioSource.MIC, 16000, false, "MIC 16k"),
        Strategy(MediaRecorder.AudioSource.MIC, 48000, false, "MIC 48k"),
        Strategy(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, false, "VOICE_RECOGNITION 16k"),
        Strategy(MediaRecorder.AudioSource.UNPROCESSED, 16000, false, "UNPROCESSED 16k"),
        Strategy(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, false, "VOICE_COMMUNICATION 16k"),
        Strategy(MediaRecorder.AudioSource.CAMCORDER, 16000, false, "CAMCORDER 16k"),
        Strategy(MediaRecorder.AudioSource.DEFAULT, 48000, false, "DEFAULT 48k"),
        Strategy(MediaRecorder.AudioSource.MIC, 16000, true, "MIC 16k 阻塞")
    )

    private fun createRecord(st: Strategy): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            st.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val a = try {
            AudioRecord(
                st.source, st.rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, FFT_SIZE * 2)
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord(${st.label}) create failed", e)
            return null
        }
        if (a.state != AudioRecord.STATE_INITIALIZED) {
            a.release()
            return null
        }
        return a
    }

    /**
     * 监督循环：只盯时钟，绝不直接调用任何可能阻塞的 API。
     * 某些 ROM 上 AudioRecord 的构造 / startRecording() / read() / stop() / release()
     * 都可能永久阻塞（无视非阻塞标志），因此这些操作全部放到独立线程执行；
     * 监督者对每个方案最多等 [PROBE_TIMEOUT_MS] 毫秒首批数据，超时立即进入下一方案，
     * 清理由独立线程完成——即使卡死在坏 ROM 上，梯队也必然逐一推进完 8 个方案。
     */
    private fun runLoop() {
        for ((i, st) in strategies.withIndex()) {
            if (!running) return
            phaseIndex = i + 1
            phaseLabel = st.label
            postStatus("正在尝试音频采集方案 ${i + 1}/${strategies.size}：${st.label}【$BUILD_TAG】")
            lastDataMs = System.currentTimeMillis()

            val gotData = AtomicBoolean(false)
            val finished = AtomicBoolean(false)
            val active = AtomicBoolean(true)
            val recRef = AtomicReference<AudioRecord?>(null)

            val attempt = Thread({
                val rec = try {
                    createRecord(st)
                } catch (e: Throwable) {
                    Log.w(TAG, "createRecord(${st.label}) threw", e)
                    null
                }
                if (rec != null) {
                    recRef.set(rec)
                    if (!running || !active.get()) {
                        // 构造太慢，监督者已放弃本方案：孤儿清理，避免占着麦克风
                        runCatching { rec.release() }
                    } else {
                        try {
                            probeAttempt(rec, st, gotData, active)
                        } catch (e: Throwable) {
                            Log.w(TAG, "probe ${st.label} died", e)
                        }
                        // 探测自行退出（用户停止 / 读取错误 / 被拆除）：此时 rec 不卡，就地释放
                        runCatching { rec.stop() }
                        runCatching { rec.release() }
                    }
                }
                finished.set(true)
            }, "motor-attempt-$i")
            attempt.isDaemon = true
            attempt.start()

            val deadline = System.currentTimeMillis() + PROBE_TIMEOUT_MS
            while (running && !gotData.get() && !finished.get() &&
                System.currentTimeMillis() < deadline
            ) {
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
            }

            if (gotData.get()) {
                // 数据正常流动：等待用户停止或读取错误而结束
                Log.i(TAG, "audio data flowing via ${st.label}")
                while (running && attempt.isAlive) {
                    try { attempt.join(200) } catch (_: InterruptedException) {}
                }
                if (attempt.isAlive) {
                    active.set(false)
                    spawnCleaner(recRef)
                }
                return
            }
            if (!running) {
                if (attempt.isAlive) {
                    active.set(false)
                    spawnCleaner(recRef)
                }
                return
            }
            // 超时仍无数据（含构造/读取卡死）：立即尝试下一方案，清理交给独立线程
            Log.w(TAG, "strategy ${st.label}: no data in ${PROBE_TIMEOUT_MS}ms, next")
            active.set(false)
            if (attempt.isAlive) spawnCleaner(recRef)
        }
        // 全部方案失败：停止看门狗刷屏，恢复按钮，保留最终排查提示
        ladderDone = true
        running = false
        spectrumView.post { btnStart.text = getString(R.string.start) }
        postStatus("已尝试 ${strategies.size} 种音频采集方案【$BUILD_TAG】均收不到数据。系统录音机正常说明麦克风硬件无恙，多为厂商隐私防护拦截第三方应用：请在手机管家/安全中心的隐私防护中为本应用放行麦克风")
    }

    /** 独立清理线程：stop→短暂等待→release 释放麦克风占用；在卡死 ROM 上可能挂起，但与监督线程隔离，不影响梯队推进 */
    private fun spawnCleaner(recRef: AtomicReference<AudioRecord?>) {
        val rec = recRef.get() ?: return
        val c = Thread({
            runCatching { rec.stop() }
            try { Thread.sleep(200) } catch (_: InterruptedException) {}
            runCatching { rec.release() }
            Log.i(TAG, "cleaner done: released")
        }, "motor-cleaner")
        c.isDaemon = true
        c.start()
    }

    /**
     * 探测线程体：用指定方案采集并做 FFT 分析。
     * 收到首批数据即置 [gotData]；用户停止 / 读取错误 / 监督者拆除（[active] 置 false）时退出。
     * 不在此处做超时判断（read 可能卡死导致判断执行不到），超时由监督者 runLoop 负责。
     */
    private fun probeAttempt(
        rec: AudioRecord, st: Strategy,
        gotData: AtomicBoolean, active: AtomicBoolean
    ) {
        val samples = ShortArray(FFT_SIZE)
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val window = DoubleArray(FFT_SIZE) {
            0.5 - 0.5 * cos(2.0 * Math.PI * it / (FFT_SIZE - 1))
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            Log.w(TAG, "startRecording(${st.label}) failed", e)
            return
        }
        Log.i(TAG, "audio started: ${st.label}")

        while (running && active.get()) {
            var read = 0
            var readError = 0
            while (read < FFT_SIZE && running && active.get()) {
                val n = if (st.blocking) {
                    rec.read(samples, read, FFT_SIZE - read)
                } else {
                    rec.read(samples, read, FFT_SIZE - read, AudioRecord.READ_NON_BLOCKING)
                }
                if (n > 0) {
                    read += n
                    lastDataMs = System.currentTimeMillis()
                    gotData.set(true)
                } else if (n < 0) {
                    readError = n
                    break
                } else {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                    }
                }
            }
            if (readError < 0) {
                if (active.get()) {
                    Log.w(TAG, "audio read error: $readError")
                    postStatus("音频读取失败（错误码 $readError），已停止")
                }
                return
            }
            if (!running || !active.get()) return
            if (read < FFT_SIZE) continue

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
                val freq = if (rms < 30.0) null else estimateFundamental(mags, st.rate)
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
                val rateHz = st.rate
                val tag = if (st === strategies[0]) "" else "［${st.label}］"
                spectrumView.post {
                    spectrumView.magnitudes = mags
                    spectrumView.sampleRate = rateHz
                    spectrumView.peakFreqHz = f ?: 0.0
                    spectrumView.invalidate()
                    tvStatus.text = "正在测量…$tag 电平：$level（RMS ${rms.toInt()}，$rateHz Hz）"
                    tvFreq.text = if (f != null)
                        getString(R.string.motor_freq_fmt, f) else getString(R.string.motor_freq_na)
                    tvRpm.text = if (d != null)
                        getString(R.string.motor_rpm_fmt, d) else getString(R.string.motor_rpm_na)
                }
            }
        Log.i(TAG, "probe exited: ${st.label}, running=$running")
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
        /** 每个方案等待首批数据的上限；超时即由监督者强制拆掉并尝试下一方案 */
        const val PROBE_TIMEOUT_MS = 5000L

        /** 构建标识：状态栏提示中携带，便于确认手机上安装的是哪个版本 */
        const val BUILD_TAG = "0101b"
    }
}