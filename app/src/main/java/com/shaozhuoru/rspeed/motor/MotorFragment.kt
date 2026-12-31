package com.shaozhuoru.rspeed.motor

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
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
 * 通过麦克风采集马达声音，FFT 识别基频，换算转速：
 *   RPM = 60 × f0 / N   （N = 每转声音脉冲数，可在界面设置）
 */
class MotorFragment : Fragment() {

    private lateinit var spectrumView: SpectrumView
    private lateinit var tvFreq: TextView
    private lateinit var tvRpm: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button

    @Volatile private var running = false
    private var worker: Thread? = null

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
        btnStart.text = getString(R.string.stop)
        tvStatus.text = getString(R.string.motor_listening)
        val t = Thread({ runLoop() }, "motor-audio")
        worker = t
        t.start()
    }

    private fun stopListening() {
        running = false
        worker?.let { runCatching { it.join(1500) } }
        worker = null
        btnStart.text = getString(R.string.start)
        tvStatus.text = ""
    }

    private fun runLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            postStatus("此设备不支持音频采集")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, FFT_SIZE * 2)
            )
        } catch (e: Exception) {
            postStatus("AudioRecord 创建失败: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            postStatus("AudioRecord 初始化失败")
            return
        }

        val samples = ShortArray(FFT_SIZE)
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        val window = DoubleArray(FFT_SIZE) {
            0.5 - 0.5 * cos(2.0 * Math.PI * it / (FFT_SIZE - 1))
        }

        try {
            rec.startRecording()
            while (running) {
                var read = 0
                var readError = false
                while (read < FFT_SIZE && running) {
                    val n = rec.read(samples, read, FFT_SIZE - read)
                    if (n < 0) {
                        readError = true
                        break
                    }
                    read += n
                }
                if (readError) {
                    postStatus("音频读取失败")
                    break
                }
                if (!running || read < FFT_SIZE) break

                for (i in 0 until FFT_SIZE) {
                    re[i] = samples[i].toDouble() * window[i]
                    im[i] = 0.0
                }
                Fft.transform(re, im)

                val half = FFT_SIZE / 2
                val mags = DoubleArray(half)
                for (i in 0 until half) {
                    mags[i] = sqrt(re[i] * re[i] + im[i] * im[i])
                }

                val freq = estimateFundamental(mags)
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
                spectrumView.post {
                    spectrumView.magnitudes = mags
                    spectrumView.sampleRate = SAMPLE_RATE
                    spectrumView.peakFreqHz = f ?: 0.0
                    spectrumView.invalidate()
                    tvFreq.text = if (f != null)
                        getString(R.string.motor_freq_fmt, f) else getString(R.string.motor_freq_na)
                    tvRpm.text = if (d != null)
                        getString(R.string.motor_rpm_fmt, d) else getString(R.string.motor_rpm_na)
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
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
    private fun estimateFundamental(mags: DoubleArray): Double? {
        val binHz = SAMPLE_RATE.toDouble() / FFT_SIZE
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
        const val SAMPLE_RATE = 16000
        const val FFT_SIZE = 4096
        const val MIN_FREQ_HZ = 80.0
        const val MAX_FREQ_HZ = 6000.0
    }
}