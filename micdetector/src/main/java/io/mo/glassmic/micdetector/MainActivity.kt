package io.mo.glassmic.micdetector

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val probe = MicProbe()

    private lateinit var statusView: TextView
    private lateinit var metricsView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var playBtn: Button
    private lateinit var saveBtn: Button
    private lateinit var waveView: WaveView
    private lateinit var spectrumView: SpectrumView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) probe.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48)
            setBackgroundColor(Color.WHITE)
        }

        root.addView(TextView(this).apply {
            text = "MicDetector"
            textSize = 22f
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = "FFT 峰值频率 + 完整频谱图 log。\nVector scope 需包含 io.mo.glassmic.micdetector。"
            textSize = 14f
            setTextColor(Color.DKGRAY)
            setPadding(0, 24, 0, 24)
        })

        metricsView = TextView(this).apply {
            text = "Peak Hz: —"
            textSize = 16f
            setTextColor(Color.BLACK)
        }
        root.addView(metricsView)

        waveView = WaveView(this)
        root.addView(
            waveView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 220
            ).also { it.topMargin = 16; it.bottomMargin = 8 }
        )

        spectrumView = SpectrumView(this)
        root.addView(
            spectrumView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 280
            ).also { it.bottomMargin = 16 }
        )

        statusView = TextView(this).apply {
            text = "点击开始录音"
            textSize = 13f
            setTextColor(Color.DKGRAY)
        }
        root.addView(statusView)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 0)
        }
        toggleBtn = Button(this).apply {
            text = "开始录音"
            setOnClickListener {
                if (probe.isRecording) probe.stop() else ensurePermissionAndStart()
            }
        }
        playBtn = Button(this).apply {
            text = "回放"
            setOnClickListener { probe.playLast() }
        }
        saveBtn = Button(this).apply {
            text = "保存 WAV+频谱"
            setOnClickListener {
                scope.launch {
                    val path = withContext(Dispatchers.IO) { probe.saveAll(this@MainActivity) }
                    statusView.text = path?.let { "已保存: $it" } ?: "保存失败"
                }
            }
        }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        buttons.addView(toggleBtn, lp)
        buttons.addView(playBtn, lp)
        buttons.addView(saveBtn, lp)
        root.addView(buttons)

        setContentView(ScrollView(this).apply { addView(root) })

        scope.launch {
            probe.state.collect { s ->
                toggleBtn.text = if (s.recording) "停止" else "开始录音"
                playBtn.isEnabled = !s.recording && s.bufferedMs > 0
                saveBtn.isEnabled = !s.recording && s.bufferedMs > 0
                metricsView.text = buildString {
                    append("Peak Hz: ${"%.1f".format(s.peakHz)}")
                    append("  (目标±容差: ${s.targetHzHint})")
                    append("\nRMS: ${"%.4f".format(s.rms)}  Peak: ${"%.3f".format(s.peak)}")
                    append("\n缓冲: ${s.bufferedMs} ms  频谱帧: ${s.spectrumFrames}")
                    if (s.spectrumLogPath != null) append("\nlog: ${s.spectrumLogPath}")
                }
                statusView.text = s.status
                waveView.points = s.waveform
                waveView.invalidate()
                spectrumView.mags = s.spectrumDb
                spectrumView.peakHz = s.peakHz
                spectrumView.binHz = s.binHz
                spectrumView.invalidate()
            }
        }
    }

    private fun ensurePermissionAndStart() {
        val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (ok) probe.start(this) else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    override fun onDestroy() {
        probe.stop()
        scope.cancel()
        super.onDestroy()
    }
}

data class ProbeUiState(
    val recording: Boolean = false,
    val rms: Float = 0f,
    val peak: Float = 0f,
    val peakHold: Float = 0f,
    val peakHz: Float = 0f,
    val binHz: Float = 0f,
    val waveform: List<Float> = List(64) { 0f },
    val spectrumDb: FloatArray = FloatArray(0),
    val spectrumFrames: Int = 0,
    val spectrumLogPath: String? = null,
    val bufferedMs: Long = 0L,
    val targetHzHint: String = "400±20",
    val status: String = "点击开始录音，验证虚拟麦克风频率注入"
)

class WaveView(context: android.content.Context) : View(context) {
    var points: List<Float> = emptyList()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1565C0")
        strokeWidth = 5f
        style = Paint.Style.STROKE
    }
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        strokeWidth = 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val mid = h / 2f
        canvas.drawLine(0f, mid, w, mid, midPaint)
        if (points.isEmpty()) return
        val step = if (points.size > 1) w / (points.size - 1) else w
        val path = Path()
        points.forEachIndexed { i, v ->
            val x = i * step
            val y = mid - v * mid * 0.9f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, linePaint)
    }
}

class SpectrumView(context: android.content.Context) : View(context) {
    var mags: FloatArray = FloatArray(0)
    var peakHz: Float = 0f
    var binHz: Float = 1f
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E7D32")
        style = Paint.Style.FILL
    }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C62828")
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 28f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(Color.parseColor("#F5F5F5"))
        if (mags.isEmpty()) {
            canvas.drawText("频谱待命", 24f, h / 2f, textPaint)
            return
        }
        // Show 0..4 kHz region for mic tests.
        val maxBin = minOf(mags.size - 1, (4000f / binHz).toInt().coerceAtLeast(8))
        val barW = w / maxBin
        var maxDb = -120f
        for (i in 1..maxBin) maxDb = maxOf(maxDb, mags[i])
        val floor = maxDb - 60f
        for (i in 1..maxBin) {
            val db = mags[i].coerceIn(floor, maxDb)
            val norm = ((db - floor) / 60f).coerceIn(0f, 1f)
            val bh = norm * (h - 8f)
            canvas.drawRect(i * barW, h - bh, (i + 1) * barW, h, barPaint)
        }
        if (peakHz > 0f && binHz > 0f) {
            val x = (peakHz / binHz) * barW
            canvas.drawLine(x, 0f, x, h, peakPaint)
            canvas.drawText("${"%.0f".format(peakHz)} Hz", x + 6f, 36f, textPaint)
        }
    }
}

class MicProbe {
    private val _state = MutableStateFlowLocal()
    val state get() = _state.flow
    val isRecording get() = _state.value.recording

    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private val pcmBuffer = ByteArrayOutputStream()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var spectrumWriter: BufferedWriter? = null
    @Volatile private var spectrumLogFile: File? = null
    private var spectrumFrames = 0

    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val FFT_SIZE = 2048
        const val HOP = 1024
        private const val TAG = "MicDetector"
    }

    fun setStatus(msg: String) {
        _state.update { it.copy(status = msg) }
    }

    fun start(activity: ComponentActivity) {
        if (_state.value.recording) return
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            setStatus("AudioRecord 不可用: $minBuf")
            return
        }
        val bufSize = minBuf * 2
        val ar = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            setStatus("AudioRecord 初始化失败")
            return
        }
        audioRecord = ar
        pcmBuffer.reset()
        spectrumFrames = 0
        openSpectrumLog(activity)
        ar.startRecording()
        _state.update {
            it.copy(
                recording = true,
                peakHold = 0f,
                spectrumFrames = 0,
                spectrumLogPath = spectrumLogFile?.absolutePath,
                status = "录音中… FFT ${FFT_SIZE}@${SAMPLE_RATE}Hz"
            )
        }
        recordJob = scope.launch {
            val analyzer = SpectrumAnalyzer(SAMPLE_RATE, FFT_SIZE)
            val buf = ShortArray(bufSize / 2)
            val wave = ArrayDeque<Float>(64)
            repeat(64) { wave.addLast(0f) }
            var peakHold = 0f
            val startMs = System.currentTimeMillis()
            while (isActive) {
                val n = ar.read(buf, 0, buf.size)
                if (n == AudioRecord.ERROR_INVALID_OPERATION ||
                    n == AudioRecord.ERROR_BAD_VALUE ||
                    n == AudioRecord.ERROR_DEAD_OBJECT
                ) {
                    Log.w(TAG, "AudioRecord.read error=$n state=${ar.recordingState} — keep UI recording")
                    kotlinx.coroutines.delay(20)
                    continue
                }
                if (n <= 0) continue
                val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) bytes.putShort(buf[i])
                synchronized(pcmBuffer) {
                    if (pcmBuffer.size() < SAMPLE_RATE * 2 * 30) {
                        pcmBuffer.write(bytes.array())
                    }
                }
                var sum = 0.0
                var peak = 0f
                for (i in 0 until n) {
                    val v = buf[i] / 32768f
                    sum += v * v
                    val a = abs(v)
                    if (a > peak) peak = a
                }
                val rms = sqrt(sum / n).toFloat()
                if (peak > peakHold) peakHold = peak
                peakHold *= 0.995f
                wave.removeFirst()
                wave.addLast(rms.coerceIn(0f, 1f))

                val frame = analyzer.push(buf, n, HOP)
                var peakHz = _state.value.peakHz
                var spectrumDb = _state.value.spectrumDb
                if (frame != null) {
                    peakHz = frame.peakHz
                    spectrumDb = FloatArray(frame.magnitudes.size) { i ->
                        SpectrumAnalyzer.db(frame.magnitudes[i])
                    }
                    spectrumFrames++
                    appendSpectrumFrame(
                        tMs = System.currentTimeMillis() - startMs,
                        frame = frame
                    )
                    Log.i(
                        TAG,
                        "spectrum frame#$spectrumFrames peakHz=${"%.1f".format(peakHz)} " +
                            "rms=${"%.4f".format(frame.rms)} mag=${"%.3f".format(frame.peakMag)}"
                    )
                }
                val bufferedMs = synchronized(pcmBuffer) {
                    pcmBuffer.size().toLong() * 1000L / (SAMPLE_RATE * 2)
                }
                val match = if (peakHz in 380f..420f) "✓≈400Hz" else ""
                _state.update { cur ->
                    // stop() may have cleared recording while we were in read()/FFT —
                    // never force recording=true again or the Stop button needs 2 taps.
                    if (!cur.recording || !isActive) cur
                    else cur.copy(
                        rms = rms,
                        peak = peak,
                        peakHold = peakHold,
                        peakHz = peakHz,
                        binHz = analyzer.binHz,
                        waveform = wave.toList(),
                        spectrumDb = spectrumDb,
                        spectrumFrames = spectrumFrames,
                        spectrumLogPath = spectrumLogFile?.absolutePath,
                        bufferedMs = bufferedMs,
                        status = "录音中 peakHz=${"%.1f".format(peakHz)} $match " +
                            "RMS=${"%.4f".format(rms)}"
                    )
                }
            }
        }
    }

    fun stop() {
        // Clear flag first so any in-flight loop iteration cannot revive "recording".
        _state.update {
            it.copy(
                recording = false,
                status = "已停止。峰值 ${"%.1f".format(it.peakHz)} Hz，" +
                    "频谱帧 ${it.spectrumFrames}，可回放/保存"
            )
        }
        recordJob?.cancel()
        recordJob = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        closeSpectrumLog()
    }

    fun playLast() {
        val data = synchronized(pcmBuffer) { pcmBuffer.toByteArray() }
        if (data.isEmpty()) {
            setStatus("没有可播放的缓冲")
            return
        }
        scope.launch {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf.coerceAtLeast(data.size))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(data, 0, data.size)
            track.play()
            withContext(Dispatchers.Main) {
                setStatus("正在回放 ${data.size * 1000L / (SAMPLE_RATE * 2)} ms…")
            }
            val durationMs = data.size * 1000L / (SAMPLE_RATE * 2)
            kotlinx.coroutines.delay(durationMs + 200)
            track.stop()
            track.release()
        }
    }

    fun saveAll(activity: ComponentActivity): String? {
        val wav = saveWav(activity) ?: return null
        val spec = spectrumLogFile?.absolutePath
        return if (spec != null) "$wav\n$spec" else wav
    }

    fun saveWav(activity: ComponentActivity): String? {
        val data = synchronized(pcmBuffer) { pcmBuffer.toByteArray() }
        if (data.isEmpty()) return null
        val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: activity.filesDir
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "mic_probe_$stamp.wav")
        FileOutputStream(file).use { fos ->
            writeWavHeader(fos, data.size, SAMPLE_RATE, CHANNELS)
            fos.write(data)
        }
        runCatching {
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (pub != null && (pub.exists() || pub.mkdirs())) {
                val copy = File(pub, file.name)
                file.copyTo(copy, overwrite = true)
                return copy.absolutePath
            }
        }
        return file.absolutePath
    }

    private fun openSpectrumLog(activity: ComponentActivity) {
        closeSpectrumLog()
        val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: activity.filesDir
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "mic_spectrum_$stamp.csv")
        val w = BufferedWriter(FileWriter(file))
        w.write("# MicDetector spectrogram log\n")
        w.write("# sample_rate=$SAMPLE_RATE fft_size=$FFT_SIZE hop=$HOP\n")
        w.write("# bin_hz=${SAMPLE_RATE.toFloat() / FFT_SIZE}\n")
        w.write("# columns: t_ms,peak_hz,peak_mag,rms,then mag[0..N] (linear)\n")
        w.flush()
        spectrumWriter = w
        spectrumLogFile = file
        // Also mirror under /sdcard/Download when possible.
        runCatching {
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (pub != null && (pub.exists() || pub.mkdirs())) {
                // keep writing to app file; copy on close
            }
        }
        Log.i(TAG, "spectrum log -> ${file.absolutePath}")
    }

    private fun appendSpectrumFrame(
        tMs: Long,
        frame: SpectrumAnalyzer.Frame
    ) {
        val w = spectrumWriter ?: return
        synchronized(this) {
            runCatching {
                w.write(tMs.toString())
                w.write(",")
                w.write(String.format(Locale.US, "%.3f", frame.peakHz))
                w.write(",")
                w.write(String.format(Locale.US, "%.6f", frame.peakMag))
                w.write(",")
                w.write(String.format(Locale.US, "%.6f", frame.rms))
                // Full spectrum (0..Nyquist inclusive)
                for (i in frame.magnitudes.indices) {
                    w.write(",")
                    w.write(String.format(Locale.US, "%.6e", frame.magnitudes[i]))
                }
                w.write("\n")
                if (spectrumFrames % 10 == 0) w.flush()
            }.onFailure {
                Log.w(TAG, "spectrum write failed: ${it.message}")
            }
        }
    }

    private fun closeSpectrumLog() {
        val w = spectrumWriter
        spectrumWriter = null
        runCatching { w?.flush(); w?.close() }
        val src = spectrumLogFile
        if (src != null && src.exists()) {
            runCatching {
                val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (pub != null && (pub.exists() || pub.mkdirs())) {
                    src.copyTo(File(pub, src.name), overwrite = true)
                }
            }
        }
    }

    private fun writeWavHeader(out: FileOutputStream, dataSize: Int, sampleRate: Int, channels: Int) {
        val byteRate = sampleRate * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)
        out.write(header.array())
    }
}

private class MutableStateFlowLocal {
    private val inner = kotlinx.coroutines.flow.MutableStateFlow(ProbeUiState())
    val flow = inner
    val value get() = inner.value
    fun update(block: (ProbeUiState) -> ProbeUiState) {
        inner.value = block(inner.value)
    }
}
