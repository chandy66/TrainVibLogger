package com.example.trainviblogger

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

data class GpsSnapshot(
    val speedMps: Float = 0f,
    val speedKmh: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val accuracyM: Float = -1f,
    val gpsTimeMs: Long = 0L
)

data class TelemetryUiState(
    val isRecording: Boolean = false,
    val speedKmh: Float = 0f,
    val gpsAccuracyM: Float = -1f,
    val ax: Float = 0f,
    val ay: Float = 0f,
    val az: Float = 0f,
    val isZeroed: Boolean = false,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val actualHz: Int = 0,
    val maxSupportedHz: Int = 0,
    val totalSamples: Long = 0L,
    val droppedSamples: Long = 0L,
    val recordingStartTimeText: String = "",
    val recordingStartMs: Long = 0L,
    val dataFolderDisplay: String = "",
    val savedFileName: String = "",
    val savedComfortFileName: String = "",
    // EN 12299 승차감 지표
    val en12299Blocks: Int = 0,
    val nmvCum: Double = 0.0,
    val nmv5s: Double = 0.0,
    val ccX: Double = 0.0,
    val ccY: Double = 0.0,
    val ccZ: Double = 0.0,
    val p95X: Double = 0.0,
    val p95Y: Double = 0.0,
    val p95Z: Double = 0.0,
    val comfortGrade: En12299Grade = En12299Grade.WAITING
)

class TrainSensorRecorder(private val context: Context) : SensorEventListener, LocationListener {

    companion object {
        private const val TARGET_HZ = 400
        private const val SAMPLING_PERIOD_US = 1_000_000 / TARGET_HZ // 2500 us
        private const val PREVIEW_PERIOD_US = 20_000                 // 대기 시 50Hz 미리보기
        private const val UI_UPDATE_INTERVAL_MS = 100L               // UI는 10Hz로 갱신
        private const val QUEUE_CAPACITY = 50_000
        private const val COMFORT_QUEUE_CAPACITY = 2_000
        private const val SUB_FOLDER_NAME = "TrainVibLogger"
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var writerThread: Thread? = null
    private var comfortWriterThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val isMonitoring = AtomicBoolean(false)
    private val isRecording = AtomicBoolean(false)
    private val logQueue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private val comfortLogQueue = ArrayBlockingQueue<String>(COMFORT_QUEUE_CAPACITY)
    private val totalSamples = AtomicLong(0L)
    private val droppedSamples = AtomicLong(0L)

    // 단말기 최대 지원 주파수와 400Hz 중 작은 값으로 EN 12299 필터 설계
    private val maxSupportedHz = computeMaxSupportedHz()
    private val effectiveFilterFs: Double =
        if (maxSupportedHz in 100 until TARGET_HZ) maxSupportedHz.toDouble() else TARGET_HZ.toDouble()
    private val en12299Processor = En12299Processor(effectiveFilterFs)

    @Volatile
    private var latestGps = GpsSnapshot()

    @Volatile
    private var latestRawAx = 0f
    @Volatile
    private var latestRawAy = 0f
    @Volatile
    private var latestRawAz = 0f

    @Volatile
    private var zeroOffsetX = 0f
    @Volatile
    private var zeroOffsetY = 0f
    @Volatile
    private var zeroOffsetZ = 0f

    private var lastUiUpdateMs = 0L
    private var hzWindowStartNs = 0L
    private var hzWindowCount = 0
    private var currentActualHz = 0

    // CSV 타임스탬프 캐싱 (초당 1회만 문자열 포맷하여 400Hz 성능 유지)
    private val csvSecFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA)
    private var lastFormattedSec = -1L
    private var cachedSecString = ""

    private val _uiState = MutableStateFlow(
        TelemetryUiState(
            maxSupportedHz = maxSupportedHz,
            dataFolderDisplay = getDefaultFolderDisplayPath()
        )
    )
    val uiState: StateFlow<TelemetryUiState> = _uiState.asStateFlow()

    private fun computeMaxSupportedHz(): Int {
        val minDelayUs = accelerometer?.minDelay ?: return 0
        return if (minDelayUs > 0) (1_000_000 / minDelayUs) else 0
    }

    private fun getDefaultFolderDisplayPath(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "내장 메모리/Download/$SUB_FOLDER_NAME"
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
            File(dir, SUB_FOLDER_NAME).absolutePath
        }
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureSensorThread() {
        if (sensorThread == null || sensorThread?.isAlive == false) {
            sensorThread = HandlerThread("Accel400HzThread").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            sensorHandler = Handler(sensorThread!!.looper)
        }
    }

    @SuppressLint("MissingPermission")
    fun startMonitoring() {
        if (accelerometer == null) return
        if (isRecording.get()) return
        if (!isMonitoring.compareAndSet(false, true)) return

        ensureSensorThread()
        sensorManager.unregisterListener(this)
        sensorManager.registerListener(
            this,
            accelerometer,
            PREVIEW_PERIOD_US,
            0,
            sensorHandler
        )

        try {
            if (hasLocationPermission() && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1000L,
                    0f,
                    this,
                    sensorThread!!.looper
                )
            }
        } catch (_: Exception) {
            // GPS 비활성 또는 권한 미허용 시 무시
        }
    }

    fun stopMonitoring() {
        if (isRecording.get()) return
        if (!isMonitoring.compareAndSet(true, false)) return

        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
    }

    /**
     * 현재 상태의 가속도(X, Y, Z) 값을 0으로 맞추는 영점 리셋
     * 대기 상태일 때는 표시되는 속도·샘플 수·승차감 지수도 함께 초기화
     */
    fun resetCurrentToZero() {
        zeroOffsetX = latestRawAx
        zeroOffsetY = latestRawAy
        zeroOffsetZ = latestRawAz

        if (!isRecording.get()) {
            latestGps = GpsSnapshot()
            totalSamples.set(0L)
            droppedSamples.set(0L)
            currentActualHz = 0
            en12299Processor.reset()
            _uiState.value = _uiState.value.copy(
                speedKmh = 0f,
                gpsAccuracyM = -1f,
                ax = 0f,
                ay = 0f,
                az = 0f,
                isZeroed = true,
                offsetX = zeroOffsetX,
                offsetY = zeroOffsetY,
                offsetZ = zeroOffsetZ,
                actualHz = 0,
                totalSamples = 0L,
                droppedSamples = 0L,
                en12299Blocks = 0,
                nmvCum = 0.0,
                nmv5s = 0.0,
                ccX = 0.0,
                ccY = 0.0,
                ccZ = 0.0,
                p95X = 0.0,
                p95Y = 0.0,
                p95Z = 0.0,
                comfortGrade = En12299Grade.WAITING
            )
        } else {
            _uiState.value = _uiState.value.copy(
                ax = 0f,
                ay = 0f,
                az = 0f,
                isZeroed = true,
                offsetX = zeroOffsetX,
                offsetY = zeroOffsetY,
                offsetZ = zeroOffsetZ
            )
        }
    }

    private fun openCsvOutputStream(fileName: String): Pair<OutputStream, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/$SUB_FOLDER_NAME"
                    )
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    val stream = resolver.openOutputStream(uri)
                    if (stream != null) {
                        return Pair(stream, "내장 메모리/Download/$SUB_FOLDER_NAME")
                    }
                }
            } catch (_: Exception) {
                // MediaStore 오류 시 앱 전용 폴더로 자동 폴백
            }
        }

        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val outDir = File(baseDir, SUB_FOLDER_NAME)
        outDir.mkdirs()
        val outFile = File(outDir, fileName)
        return Pair(FileOutputStream(outFile, false), outDir.absolutePath)
    }

    @SuppressLint("MissingPermission")
    fun startRecording() {
        if (isRecording.get() || accelerometer == null) return

        totalSamples.set(0L)
        droppedSamples.set(0L)
        logQueue.clear()
        comfortLogQueue.clear()
        hzWindowStartNs = 0L
        hzWindowCount = 0
        currentActualHz = 0
        lastUiUpdateMs = 0L
        en12299Processor.reset()

        val nowMs = System.currentTimeMillis()
        val fileTimestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val displayStartTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(nowMs))
        val rawFileName = "train_400hz_$fileTimestamp.csv"
        val comfortFileName = "train_en12299_$fileTimestamp.csv"

        val (rawStream, folderDisplay) = openCsvOutputStream(rawFileName)
        val (comfortStream, _) = openCsvOutputStream(comfortFileName)

        isRecording.set(true)
        isMonitoring.set(true)

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrainVibLogger::RecorderWakeLock"
        ).apply { acquire(4 * 60 * 60 * 1000L) }

        writerThread = Thread({
            writeRawLoop(rawStream)
        }, "CsvWriterThread").apply { start() }

        comfortWriterThread = Thread({
            writeComfortLoop(comfortStream)
        }, "ComfortCsvWriterThread").apply { start() }

        ensureSensorThread()

        sensorManager.unregisterListener(this)
        sensorManager.registerListener(
            this,
            accelerometer,
            SAMPLING_PERIOD_US,
            0,
            sensorHandler
        )

        try {
            if (hasLocationPermission() && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.removeUpdates(this)
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    500L,
                    0f,
                    this,
                    sensorThread!!.looper
                )
            }
        } catch (_: Exception) {
            // GPS 오류 시 가속도 측정은 계속 진행
        }

        _uiState.value = _uiState.value.copy(
            isRecording = true,
            recordingStartTimeText = displayStartTime,
            recordingStartMs = nowMs,
            dataFolderDisplay = folderDisplay,
            savedFileName = rawFileName,
            savedComfortFileName = comfortFileName,
            totalSamples = 0L,
            droppedSamples = 0L,
            en12299Blocks = 0,
            nmvCum = 0.0,
            nmv5s = 0.0,
            ccX = 0.0,
            ccY = 0.0,
            ccZ = 0.0,
            p95X = 0.0,
            p95Y = 0.0,
            p95Z = 0.0,
            comfortGrade = En12299Grade.WAITING
        )
    }

    fun stopRecording() {
        if (!isRecording.compareAndSet(true, false)) return

        // 5초 미만이지만 1초 이상 측정 후 중지한 경우에도 최종 EN 12299 참고치 반영
        val finalSummary = en12299Processor.flushIfNoBlocksYet(minSamples = 200)
        if (finalSummary != null && _uiState.value.en12299Blocks == 0) {
            enqueueComfortRow(finalSummary, System.currentTimeMillis(), latestGps.speedKmh)
            applyComfortSummaryToUi(finalSummary)
        }

        writerThread?.join(3000L)
        writerThread = null

        comfortWriterThread?.join(3000L)
        comfortWriterThread = null

        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null

        _uiState.value = _uiState.value.copy(isRecording = false)

        if (isMonitoring.get() && accelerometer != null) {
            sensorManager.unregisterListener(this)
            sensorManager.registerListener(
                this,
                accelerometer,
                PREVIEW_PERIOD_US,
                0,
                sensorHandler
            )
        }
    }

    fun release() {
        stopRecording()
        stopMonitoring()
    }

    private fun applyComfortSummaryToUi(s: En12299BlockSummary) {
        _uiState.value = _uiState.value.copy(
            en12299Blocks = s.blockIndex,
            nmvCum = s.nmvCum,
            nmv5s = s.nmv5s,
            ccX = s.ccX,
            ccY = s.ccY,
            ccZ = s.ccZ,
            p95X = s.p95X,
            p95Y = s.p95Y,
            p95Z = s.p95Z,
            comfortGrade = s.grade
        )
    }

    private fun enqueueComfortRow(s: En12299BlockSummary, epochMs: Long, speedKmh: Float) {
        val dt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(epochMs))
        val row = String.format(
            Locale.US,
            "%d,%s,%.2f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.3f,%.3f,%s",
            s.blockIndex, dt, speedKmh,
            s.ccX, s.ccY, s.ccZ,
            s.p95X, s.p95Y, s.p95Z,
            s.nmv5s, s.nmvCum, s.grade.labelEn
        )
        comfortLogQueue.offer(row)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val rawAx = event.values[0]
        val rawAy = event.values[1]
        val rawAz = event.values[2]
        latestRawAx = rawAx
        latestRawAy = rawAy
        latestRawAz = rawAz

        val ax = rawAx - zeroOffsetX
        val ay = rawAy - zeroOffsetY
        val az = rawAz - zeroOffsetZ

        val sensorNs = event.timestamp
        val epochMs = System.currentTimeMillis()
        val gps = latestGps

        if (isRecording.get()) {
            // EN 12299 실시간 주파수 가중 필터(Wd, Wb) 및 5초 RMS/N_MV 처리
            val (weighted, completedBlock) = en12299Processor.processSample(
                rawAx.toDouble(),
                rawAy.toDouble(),
                rawAz.toDouble(),
                sensorNs
            )

            if (completedBlock != null) {
                enqueueComfortRow(completedBlock, epochMs, gps.speedKmh)
                applyComfortSummaryToUi(completedBlock)
            }

            val sec = epochMs / 1000L
            if (sec != lastFormattedSec) {
                lastFormattedSec = sec
                cachedSecString = csvSecFormatter.format(Date(epochMs))
            }
            val millis = (epochMs % 1000L).toInt()

            val line = StringBuilder(220)
                .append(epochMs).append(',')
                .append(cachedSecString).append('.')
                .append(if (millis < 10) "00" else if (millis < 100) "0" else "").append(millis).append(',')
                .append(sensorNs).append(',')
                .append(ax).append(',')
                .append(ay).append(',')
                .append(az).append(',')
                .append(rawAx).append(',')
                .append(rawAy).append(',')
                .append(rawAz).append(',')
                .append(weighted.wx.toFloat()).append(',')
                .append(weighted.wy.toFloat()).append(',')
                .append(weighted.wz.toFloat()).append(',')
                .append(gps.speedKmh).append(',')
                .append(gps.speedMps).append(',')
                .append(gps.lat).append(',')
                .append(gps.lon).append(',')
                .append(gps.accuracyM).append(',')
                .append(gps.gpsTimeMs)
                .toString()

            if (!logQueue.offer(line)) {
                droppedSamples.incrementAndGet()
            }

            val count = totalSamples.incrementAndGet()

            if (hzWindowStartNs == 0L) {
                hzWindowStartNs = sensorNs
            }
            hzWindowCount++
            val elapsedNs = sensorNs - hzWindowStartNs
            if (elapsedNs >= 1_000_000_000L) {
                currentActualHz = (hzWindowCount * 1_000_000_000.0 / elapsedNs).toInt()
                hzWindowStartNs = sensorNs
                hzWindowCount = 0
            }

            if (epochMs - lastUiUpdateMs >= UI_UPDATE_INTERVAL_MS) {
                lastUiUpdateMs = epochMs
                _uiState.value = _uiState.value.copy(
                    speedKmh = gps.speedKmh,
                    gpsAccuracyM = gps.accuracyM,
                    ax = ax,
                    ay = ay,
                    az = az,
                    actualHz = currentActualHz,
                    totalSamples = count,
                    droppedSamples = droppedSamples.get()
                )
            }
        } else {
            if (epochMs - lastUiUpdateMs >= UI_UPDATE_INTERVAL_MS) {
                lastUiUpdateMs = epochMs
                _uiState.value = _uiState.value.copy(
                    speedKmh = gps.speedKmh,
                    gpsAccuracyM = gps.accuracyM,
                    ax = ax,
                    ay = ay,
                    az = az
                )
            }
        }
    }

    override fun onLocationChanged(location: Location) {
        val mps = if (location.hasSpeed()) location.speed else 0f
        latestGps = GpsSnapshot(
            speedMps = mps,
            speedKmh = mps * 3.6f,
            lat = location.latitude,
            lon = location.longitude,
            accuracyM = if (location.hasAccuracy()) location.accuracy else -1f,
            gpsTimeMs = location.time
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun writeRawLoop(outputStream: OutputStream) {
        BufferedWriter(OutputStreamWriter(outputStream, Charsets.UTF_8), 64 * 1024).use { writer ->
            writer.write(
                "epoch_ms,datetime,sensor_ns,ax_mps2,ay_mps2,az_mps2,raw_ax_mps2,raw_ay_mps2,raw_az_mps2,wx_wd_mps2,wy_wd_mps2,wz_wb_mps2,speed_kmh,speed_mps,lat,lon,gps_acc_m,gps_time_ms\n"
            )
            var linesSinceFlush = 0
            while (isRecording.get() || logQueue.isNotEmpty()) {
                val line = logQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                writer.write(line)
                writer.newLine()
                linesSinceFlush++
                if (linesSinceFlush >= 400) {
                    writer.flush()
                    linesSinceFlush = 0
                }
            }
            writer.flush()
        }
    }

    private fun writeComfortLoop(outputStream: OutputStream) {
        BufferedWriter(OutputStreamWriter(outputStream, Charsets.UTF_8), 16 * 1024).use { writer ->
            writer.write(
                "block_idx,datetime,speed_kmh,cc_x_wd,cc_y_wd,cc_z_wb,p95_x_wd,p95_y_wd,p95_z_wb,nmv_5s,nmv_cum,grade\n"
            )
            while (isRecording.get() || comfortLogQueue.isNotEmpty()) {
                val line = comfortLogQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                writer.write(line)
                writer.newLine()
                writer.flush()
            }
            writer.flush()
        }
    }
}
