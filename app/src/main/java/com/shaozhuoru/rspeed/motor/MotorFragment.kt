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

    /** 最近一次收到音频数据的时间 */
    @Volatile private var lastDataMs = 0L

    /** 当前采集方案编号（1 起）；看门狗提示与梯队进度保持一致 */
    @Volatile private var phaseIndex = 0
    @Volatile private var phaseLabel = ""
    @Volatile private var ladderDone = false
    /** 梯队总数：自动模式为方案数，手动模式为 1 */
    private var ladderTotal = 0

    /** 手动选择的方案位置（0 = 自动逐一尝试；1..8 = 指定方案） */
    private var manualIndex = 0

    // ---- 当前尝试的状态：梯队推进全部由主线程看门狗驱动，探测线程只写不决策 ----
    @Volatile private var gotData = false
    @Volatile private var activeFlag = false
    @Volatile private var stage = ""
    @Volatile private var recRef: AudioRecord? = null
    private var attemptThread: Thread? = null
    private var attemptStartMs = 0L

    private val watchdog = Handler(Looper.getMainLooper())
    private val watchdogTask = object : Runnable {
        override fun run() {
            try {
                if (running && !ladderDone && !gotData) {
                    val elapsed = System.currentTimeMillis() - attemptStartMs
                    val dead = attemptThread?.let { !it.isAlive } ?: false
                    if (dead || elapsed > PROBE_TIMEOUT_MS) {
                        // 探测线程已结束或超时：放弃当前方案，推进梯队（主线程驱动，绝不阻塞）
                        abandonCurrentAttempt()
                    } else {
                        val staleSec = (System.currentTimeMillis() - lastDataMs) / 1000
                        postStatus("方案 $phaseIndex/$ladderTotal（$phaseLabel）$stage，已 $staleSec 秒【$BUILD_TAG】")
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "watchdog error", e)
            } finally {
                watchdog.postDelayed(this, 1000)
            }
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

        // 采集方案选择：0 = 自动逐一尝试；1..8 = 手动指定单个方案
        val stratSpinner = view.findViewById<Spinner>(R.id.spinnerStrategy)
        stratSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_dropdown_item,
            listOf(getString(R.string.motor_strategy_auto)) +
                strategies.mapIndexed { i, s -> "方案${i + 1}：${s.label}" }
        )
        stratSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                manualIndex = position
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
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
        ladderDone = false
        ladderTotal = if (manualIndex > 0) 1 else strategies.size
        btnStart.text = getString(R.string.stop)
        tvStatus.text = getString(R.string.motor_listening)
        startAttempt(if (manualIndex > 0) manualIndex - 1 else 0)
        watchdog.removeCallbacks(watchdogTask)
        watchdog.postDelayed(watchdogTask, 1000)
    }

    private fun stopListening() {
        running = false
        activeFlag = false
        watchdog.removeCallbacks(watchdogTask)
        spawnCleaner()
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
     * 启动第 idx 个方案的探测线程。梯队推进完全由主线程看门狗负责：
     * 探测线程可能卡死在 AudioRecord 的任何调用里（某些 ROM 上构造 /
     * startRecording / read / stop / release 都会永久阻塞），看门狗每秒检查，
     * 超时（[PROBE_TIMEOUT_MS]）或线程意外结束即放弃当前方案并推进，
     * 因此无论探测线程卡在哪里，梯队都必然走完。
     */
    private fun startAttempt(idx: Int) {
        val st = strategies[idx]
        phaseIndex = idx + 1
        phaseLabel = st.label
        lastDataMs = System.currentTimeMillis()
        attemptStartMs = lastDataMs
        gotData = false
        activeFlag = true
        recRef = null
        stage = "创建 AudioRecord…"
        postStatus(
            if (ladderTotal > 1) "正在尝试方案 ${idx + 1}/$ladderTotal：${st.label}【$BUILD_TAG】"
            else "正在尝试方案：${st.label}【$BUILD_TAG】"
        )
        val t = Thread({
            try {
                val rec = createRecord(st)
                if (rec == null) {
                    stage = "AudioRecord 创建失败（该方案不可用）"
                    return@Thread
                }
                recRef = rec
                if (!running || !activeFlag) {
                    // 看门狗已放弃本方案：自行释放，避免占着麦克风
                    runCatching { rec.release() }
                    return@Thread
                }
                stage = "startRecording…"
                probeAttempt(rec, st)
                // 探测正常返回（读取错误等）：若清理线程尚未接管则就地释放
                if (recRef === rec) {
                    recRef = null
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                }
            } catch (e: Throwable) {
                stage = "探测线程异常：${e.javaClass.simpleName}"
                Log.w(TAG, "attempt ${st.label} died", e)
            }
        }, "motor-attempt-$idx")
        t.isDaemon = true
        attemptThread = t
        t.start()
    }

    /** 放弃当前方案：清理资源并推进梯队（自动模式进下一个；手动模式直接结束并提示） */
    private fun abandonCurrentAttempt() {
        activeFlag = false
        spawnCleaner()
        if (manualIndex > 0) {
            ladderDone = true
            running = false
            spectrumView.post { btnStart.text = getString(R.string.start) }
            postStatus("方案 $phaseIndex（$phaseLabel）超时：停在“${stage}”，未收到数据【$BUILD_TAG】。可在“音频采集方案”下拉框换其他方案逐个尝试")
            return
        }
        if (phaseIndex < strategies.size) {
            startAttempt(phaseIndex) // phaseIndex 为当前 1 起编号，下一个 0 起下标即 phaseIndex
        } else {
            ladderDone = true
            running = false
            spectrumView.post { btnStart.text = getString(R.string.start) }
            postStatus("已尝试 ${strategies.size} 种音频采集方案【$BUILD_TAG】均收不到数据。系统录音机正常说明麦克风硬件无恙，多为厂商隐私防护拦截第三方应用：请在手机管家/安全中心的隐私防护中为本应用放行麦克风")
        }
    }

    /** 清理线程：stop→短暂等待→release 释放麦克风占用；卡死 ROM 上可能挂起，但与梯队推进隔离 */
    private fun spawnCleaner() {
        val rec = recRef ?: return
        recRef = null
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
     * 收到首批数据即置 [gotData]；用户停止 / 看门狗放弃（[activeFlag] 置 false）/
     * 读取错误时退出。不做超时判断（read 可能卡死导致判断执行不到），
     * 超时与方案推进由主线程看门狗负责。
     */
    private fun probeAttempt(rec: AudioRecord, st: Strategy) {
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
            stage = "startRecording 失败：${e.javaClass.simpleName}"
            return
        }
        Log.i(TAG, "audio started: ${st.label}")
        stage = "已启动，等待音频数据…"

        while (running && activeFlag) {
            var read = 0
            var readError = 0
            while (read < FFT_SIZE && running && activeFlag) {
                val n = try {
                    if (st.blocking) {
                        rec.read(samples, read, FFT_SIZE - read)
                    } else {
                        rec.read(samples, read, FFT_SIZE - read, AudioRecord.READ_NON_BLOCKING)
                    }
                } catch (e: Exception) {
                    // 清理线程并发 release 后 read 可能抛异常：视为退出
                    Log.w(TAG, "read(${st.label}) threw", e)
                    -1
                }
                if (n > 0) {
                    read += n
                    lastDataMs = System.currentTimeMillis()
                    gotData = true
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
                if (activeFlag && running) {
                    Log.w(TAG, "audio read error: $readError")
                    postStatus("音频读取失败（错误码 $readError），已停止【$BUILD_TAG】")
                    running = false
                    ladderDone = true
                    spectrumView.post { btnStart.text = getString(R.string.start) }
                }
                return
            }
            if (!running || !activeFlag) return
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
        const val BUILD_TAG = "0102a"
    }
}