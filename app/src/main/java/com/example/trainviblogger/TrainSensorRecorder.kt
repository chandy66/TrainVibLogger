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
import android.os.SystemClock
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

data class GpsSnapshot(
    val hasFix: Boolean = false,
    val speedMps: Float = 0f,
    val speedKmh: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val altitudeM: Double = 0.0,
    val hasAltitude: Boolean = false,
    val bearingDeg: Float = -1f,
    val accuracyM: Float = -1f,
    val gpsTimeMs: Long = 0L
)

data class TelemetryUiState(
    val isRecording: Boolean = false,
    // GPS 속도 및 위치 정보
    val hasGpsFix: Boolean = false,
    val speedKmh: Float = 0f,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val altitudeM: Double = 0.0,
    val hasAltitude: Boolean = false,
    val bearingDeg: Float = -1f,
    val gpsAccuracyM: Float = -1f,
    val gpsTimeText: String = "",
    // 3축 가속도 (열차 좌표계: X=전후, Y=좌우, Z=상하, m/s^2)
    val ax: Float = 0f,
    val ay: Float = 0f,
    val az: Float = 0f,
    // 3축 자이로 각속도 (열차 좌표계: X=Roll 전후축, Y=Pitch 좌우축, Z=Yaw 상하축, deg/s)
    val hasGyroscope: Boolean = false,
    val gxDps: Float = 0f,
    val gyDps: Float = 0f,
    val gzDps: Float = 0f,
    // 영점 보정 상태 (가속도 + 자이로 공통)
    val isZeroed: Boolean = false,
    val isCalibratingZero: Boolean = false,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val offsetZ: Float = 0f,
    val gyroOffsetXDps: Float = 0f,
    val gyroOffsetYDps: Float = 0f,
    val gyroOffsetZDps: Float = 0f,
    // 샘플링 및 저장 정보
    val actualHz: Int = 0,
    val maxSupportedHz: Int = 0,
    val gyroMaxSupportedHz: Int = 0,
    val totalSamples: Long = 0L,
    val droppedSamples: Long = 0L,
    val recordingStartTimeText: String = "",
    val recordingStartMs: Long = 0L,
    val dataFolderDisplay: String = "",
    val savedFileName: String = "",
    val savedSlimFileName: String = "",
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

/**
 * 열차 표준 좌표계 매핑 (스마트폰을 화면 위·상단이 진행방향을 향하게 평평히 거치 기준):
 * - X축 (전후·종방향, Roll축)  = 스마트폰 Y축 (+values[1])
 * - Y축 (좌우·횡방향, Pitch축) = 스마트폰 -X축 (-values[0])  [오른손 좌표계 유지]
 * - Z축 (상하·수직방향, Yaw축) = 스마트폰 Z축 (+values[2])
 */
class TrainSensorRecorder(private val context: Context) : SensorEventListener, LocationListener {

    companion object {
        private const val TARGET_HZ = 400
        private const val SAMPLING_PERIOD_US = 1_000_000 / TARGET_HZ // 2500 us
        private const val PREVIEW_PERIOD_US = 20_000                 // 대기 시 50Hz 미리보기
        private const val UI_UPDATE_INTERVAL_MS = 100L               // UI는 10Hz로 갱신
        private const val QUEUE_CAPACITY = 50_000
        private const val COMFORT_QUEUE_CAPACITY = 2_000
        private const val SUB_FOLDER_NAME = "TrainVibLogger"
        private const val RAD_TO_DEG = 57.2957795f

        // 0점 리셋 시 버튼 터치 충격 회피(150ms) + 평균 샘플링(500ms)
        private const val ZERO_SETTLE_DELAY_MS = 150L
        private const val ZERO_AVERAGE_WINDOW_MS = 500L
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var writerThread: Thread? = null
    private var comfortWriterThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val isMonitoring = AtomicBoolean(false)
    private val isRecording = AtomicBoolean(false)
    private data class RawSampleLines(val fullLine: String, val slimLine: String)

    private val logQueue = ArrayBlockingQueue<RawSampleLines>(QUEUE_CAPACITY)
    private val comfortLogQueue = ArrayBlockingQueue<String>(COMFORT_QUEUE_CAPACITY)
    private val totalSamples = AtomicLong(0L)
    private val droppedSamples = AtomicLong(0L)

    private val maxSupportedHz = computeMaxSupportedHz(accelerometer)
    private val gyroMaxSupportedHz = computeMaxSupportedHz(gyroscope)
    private val effectiveFilterFs: Double =
        if (maxSupportedHz in 100 until TARGET_HZ) maxSupportedHz.toDouble() else TARGET_HZ.toDouble()
    private val en12299Processor = En12299Processor(effectiveFilterFs)

    @Volatile
    private var latestGps = GpsSnapshot()

    // 최신 원본 가속도 (열차 좌표계 X=전후, Y=좌우, Z=상하, m/s^2)
    @Volatile
    private var latestRawAx = 0f
    @Volatile
    private var latestRawAy = 0f
    @Volatile
    private var latestRawAz = 0f

    // 최신 원본 자이로 각속도 (열차 좌표계 X=Roll, Y=Pitch, Z=Yaw, rad/s)
    @Volatile
    private var latestRawGx = 0f
    @Volatile
    private var latestRawGy = 0f
    @Volatile
    private var latestRawGz = 0f

    // 영점 리셋 오프셋 (가속도 + 자이로 바이어스)
    @Volatile
    private var zeroOffsetX = 0f
    @Volatile
    private var zeroOffsetY = 0f
    @Volatile
    private var zeroOffsetZ = 0f

    @Volatile
    private var gyroOffsetX = 0f
    @Volatile
    private var gyroOffsetY = 0f
    @Volatile
    private var gyroOffsetZ = 0f

    // 평균 영점 보정 누적 상태 (sensorThread에서만 접근)
    private var isCalibratingZero = false
    private var calibSettleUntilMs = 0L
    private var calibEndMs = 0L
    private var calibAccSumX = 0.0
    private var calibAccSumY = 0.0
    private var calibAccSumZ = 0.0
    private var calibAccCount = 0
    private var calibGyroSumX = 0.0
    private var calibGyroSumY = 0.0
    private var calibGyroSumZ = 0.0
    private var calibGyroCount = 0

    private var lastUiUpdateMs = 0L
    private var hzWindowStartNs = 0L
    private var hzWindowCount = 0
    private var currentActualHz = 0

    // CSV 타임스탬프 캐싱 (초당 1회만 문자열 포맷하여 400Hz 성능 유지)
    private val csvDateFormatter = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
    private val csvTimeFormatter = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private val gpsTimeFormatter = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private var lastFormattedSec = -1L
    private var cachedDateString = ""
    private var cachedTimeString = ""

    private val _uiState = MutableStateFlow(
        TelemetryUiState(
            hasGyroscope = gyroscope != null,
            maxSupportedHz = maxSupportedHz,
            gyroMaxSupportedHz = gyroMaxSupportedHz,
            dataFolderDisplay = getDefaultFolderDisplayPath()
        )
    )
    val uiState: StateFlow<TelemetryUiState> = _uiState.asStateFlow()

    private fun computeMaxSupportedHz(sensor: Sensor?): Int {
        val minDelayUs = sensor?.minDelay ?: return 0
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
            sensorThread = HandlerThread("AccelGyro400HzThread").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            sensorHandler = Handler(sensorThread!!.looper)
        }
    }

    private fun registerMotionSensors(samplingPeriodUs: Int) {
        sensorManager.unregisterListener(this)
        accelerometer?.let {
            sensorManager.registerListener(this, it, samplingPeriodUs, 0, sensorHandler)
        }
        gyroscope?.let {
            sensorManager.registerListener(this, it, samplingPeriodUs, 0, sensorHandler)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestGpsUpdates(minTimeMs: Long) {
        try {
            if (hasLocationPermission() && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.removeUpdates(this)
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    minTimeMs,
                    0f,
                    this,
                    sensorThread!!.looper
                )
            }
        } catch (_: Exception) {
            // GPS 비활성 또는 권한 미허용 시 가속도·자이로 측정은 계속 진행
        }
    }

    fun startMonitoring() {
        if (accelerometer == null) return
        if (isRecording.get()) return
        if (!isMonitoring.compareAndSet(false, true)) return

        ensureSensorThread()
        registerMotionSensors(PREVIEW_PERIOD_US)
        requestGpsUpdates(1000L)
    }

    fun stopMonitoring() {
        if (isRecording.get()) return
        if (!isMonitoring.compareAndSet(true, false)) return

        isCalibratingZero = false
        _uiState.value = _uiState.value.copy(isCalibratingZero = false)

        sensorManager.unregisterListener(this)
        try {
            locationManager.removeUpdates(this)
        } catch (_: Exception) {
        }
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
    }

    /**
     * 가속도(X, Y, Z)와 자이로(Roll, Pitch, Yaw)를 동시에 0점 보정
     * 버튼 터치 진동이 가라앉은 뒤(150ms) 약 0.5초간 평균값으로 정밀 영점 설정
     */
    fun resetCurrentToZero() {
        if (_uiState.value.isCalibratingZero) return

        ensureSensorThread()
        val handler = sensorHandler ?: return

        _uiState.value = _uiState.value.copy(isCalibratingZero = true)

        handler.post {
            val now = SystemClock.elapsedRealtime()
            isCalibratingZero = true
            calibSettleUntilMs = now + ZERO_SETTLE_DELAY_MS
            calibEndMs = calibSettleUntilMs + ZERO_AVERAGE_WINDOW_MS
            calibAccSumX = 0.0
            calibAccSumY = 0.0
            calibAccSumZ = 0.0
            calibAccCount = 0
            calibGyroSumX = 0.0
            calibGyroSumY = 0.0
            calibGyroSumZ = 0.0
            calibGyroCount = 0
        }

        // 센서 이벤트가 지연되더라도 최대 0.8초 내에 반드시 보정 완료
        handler.postDelayed(
            {
                if (isCalibratingZero) {
                    finishZeroCalibrationOnSensorThread()
                }
            },
            ZERO_SETTLE_DELAY_MS + ZERO_AVERAGE_WINDOW_MS + 150L
        )
    }

    private fun finishZeroCalibrationOnSensorThread() {
        if (!isCalibratingZero) return
        isCalibratingZero = false

        zeroOffsetX = if (calibAccCount > 0) (calibAccSumX / calibAccCount).toFloat() else latestRawAx
        zeroOffsetY = if (calibAccCount > 0) (calibAccSumY / calibAccCount).toFloat() else latestRawAy
        zeroOffsetZ = if (calibAccCount > 0) (calibAccSumZ / calibAccCount).toFloat() else latestRawAz

        gyroOffsetX = if (calibGyroCount > 0) (calibGyroSumX / calibGyroCount).toFloat() else latestRawGx
        gyroOffsetY = if (calibGyroCount > 0) (calibGyroSumY / calibGyroCount).toFloat() else latestRawGy
        gyroOffsetZ = if (calibGyroCount > 0) (calibGyroSumZ / calibGyroCount).toFloat() else latestRawGz

        val gyroOffXDps = gyroOffsetX * RAD_TO_DEG
        val gyroOffYDps = gyroOffsetY * RAD_TO_DEG
        val gyroOffZDps = gyroOffsetZ * RAD_TO_DEG

        if (!isRecording.get()) {
            latestGps = GpsSnapshot()
            totalSamples.set(0L)
            droppedSamples.set(0L)
            currentActualHz = 0
            en12299Processor.reset()
            _uiState.value = _uiState.value.copy(
                hasGpsFix = false,
                speedKmh = 0f,
                lat = 0.0,
                lon = 0.0,
                altitudeM = 0.0,
                hasAltitude = false,
                bearingDeg = -1f,
                gpsAccuracyM = -1f,
                gpsTimeText = "",
                ax = 0f,
                ay = 0f,
                az = 0f,
                gxDps = 0f,
                gyDps = 0f,
                gzDps = 0f,
                isZeroed = true,
                isCalibratingZero = false,
                offsetX = zeroOffsetX,
                offsetY = zeroOffsetY,
                offsetZ = zeroOffsetZ,
                gyroOffsetXDps = gyroOffXDps,
                gyroOffsetYDps = gyroOffYDps,
                gyroOffsetZDps = gyroOffZDps,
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
                gxDps = 0f,
                gyDps = 0f,
                gzDps = 0f,
                isZeroed = true,
                isCalibratingZero = false,
                offsetX = zeroOffsetX,
                offsetY = zeroOffsetY,
                offsetZ = zeroOffsetZ,
                gyroOffsetXDps = gyroOffXDps,
                gyroOffsetYDps = gyroOffYDps,
                gyroOffsetZDps = gyroOffZDps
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
                // MediaStore 오류 시 앱 전용 폴더로 폴백
            }
        }

        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val outDir = File(baseDir, SUB_FOLDER_NAME)
        outDir.mkdirs()
        val outFile = File(outDir, fileName)
        return Pair(FileOutputStream(outFile, false), outDir.absolutePath)
    }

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
        val slimFileName = "train_400hz_slim_$fileTimestamp.csv"
        val comfortFileName = "train_en12299_$fileTimestamp.csv"

        val (rawStream, folderDisplay) = openCsvOutputStream(rawFileName)
        val (slimStream, _) = openCsvOutputStream(slimFileName)
        val (comfortStream, _) = openCsvOutputStream(comfortFileName)

        isRecording.set(true)
        isMonitoring.set(true)

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrainVibLogger::RecorderWakeLock"
        ).apply { acquire(4 * 60 * 60 * 1000L) }

        writerThread = Thread({
            writeRawLoop(rawStream, slimStream)
        }, "CsvWriterThread").apply { start() }

        comfortWriterThread = Thread({
            writeComfortLoop(comfortStream)
        }, "ComfortCsvWriterThread").apply { start() }

        ensureSensorThread()
        registerMotionSensors(SAMPLING_PERIOD_US)
        requestGpsUpdates(500L)

        _uiState.value = _uiState.value.copy(
            isRecording = true,
            recordingStartTimeText = displayStartTime,
            recordingStartMs = nowMs,
            dataFolderDisplay = folderDisplay,
            savedFileName = rawFileName,
            savedSlimFileName = slimFileName,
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

        val finalSummary = en12299Processor.flushIfNoBlocksYet(minSamples = 200)
        if (finalSummary != null && _uiState.value.en12299Blocks == 0) {
            enqueueComfortRow(finalSummary, System.currentTimeMillis(), latestGps)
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
            registerMotionSensors(PREVIEW_PERIOD_US)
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

    private fun enqueueComfortRow(s: En12299BlockSummary, epochMs: Long, gps: GpsSnapshot) {
        val nowDate = Date(epochMs)
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(nowDate)
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(nowDate)
        val row = String.format(
            Locale.US,
            "%d,%s,%s,%.2f,%.7f,%.7f,%.2f,%.1f,%.1f,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.3f,%.3f,%s",
            s.blockIndex, dateStr, timeStr, gps.speedKmh,
            gps.lat, gps.lon, gps.altitudeM, gps.bearingDeg, gps.accuracyM,
            s.ccX, s.ccY, s.ccZ,
            s.p95X, s.p95Y, s.p95Z,
            s.nmv5s, s.nmvCum, s.grade.labelEn
        )
        comfortLogQueue.offer(row)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                // 열차 좌표계 매핑: X(전후 Roll)=+devY, Y(좌우 Pitch)=-devX, Z(상하 Yaw)=+devZ
                val rawGx = event.values[1]
                val rawGy = -event.values[0]
                val rawGz = event.values[2]
                latestRawGx = rawGx
                latestRawGy = rawGy
                latestRawGz = rawGz

                if (isCalibratingZero) {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= calibSettleUntilMs) {
                        calibGyroSumX += rawGx
                        calibGyroSumY += rawGy
                        calibGyroSumZ += rawGz
                        calibGyroCount++
                    }
                    if (now >= calibEndMs) {
                        finishZeroCalibrationOnSensorThread()
                    }
                }
                return
            }
            Sensor.TYPE_ACCELEROMETER -> {
                // 열차 좌표계 매핑: X(전후)=+devY, Y(좌우)=-devX, Z(상하)=+devZ
                val rawAx = event.values[1]
                val rawAy = -event.values[0]
                val rawAz = event.values[2]
                latestRawAx = rawAx
                latestRawAy = rawAy
                latestRawAz = rawAz

                if (isCalibratingZero) {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= calibSettleUntilMs) {
                        calibAccSumX += rawAx
                        calibAccSumY += rawAy
                        calibAccSumZ += rawAz
                        calibAccCount++
                    }
                    if (now >= calibEndMs) {
                        finishZeroCalibrationOnSensorThread()
                    }
                }

                val ax = rawAx - zeroOffsetX
                val ay = rawAy - zeroOffsetY
                val az = rawAz - zeroOffsetZ

                val rawGx = latestRawGx
                val rawGy = latestRawGy
                val rawGz = latestRawGz

                val gxRads = rawGx - gyroOffsetX
                val gyRads = rawGy - gyroOffsetY
                val gzRads = rawGz - gyroOffsetZ

                val gxDps = gxRads * RAD_TO_DEG
                val gyDps = gyRads * RAD_TO_DEG
                val gzDps = gzRads * RAD_TO_DEG

                val sensorNs = event.timestamp
                val epochMs = System.currentTimeMillis()
                val gps = latestGps

                if (isRecording.get()) {
                    val (weighted, completedBlock) = en12299Processor.processSample(
                        rawAx.toDouble(),
                        rawAy.toDouble(),
                        rawAz.toDouble(),
                        sensorNs
                    )

                    if (completedBlock != null) {
                        enqueueComfortRow(completedBlock, epochMs, gps)
                        applyComfortSummaryToUi(completedBlock)
                    }

                    val sec = epochMs / 1000L
                    if (sec != lastFormattedSec) {
                        lastFormattedSec = sec
                        val nowDate = Date(epochMs)
                        cachedDateString = csvDateFormatter.format(nowDate)
                        cachedTimeString = csvTimeFormatter.format(nowDate)
                    }
                    val millis = (epochMs % 1000L).toInt()
                    val timeStr = StringBuilder(12)
                        .append(cachedTimeString).append('.')
                        .append(if (millis < 10) "00" else if (millis < 100) "0" else "").append(millis)
                        .toString()

                    val fullLine = StringBuilder(350)
                        .append(epochMs).append(',')
                        .append(cachedDateString).append(',')
                        .append(timeStr).append(',')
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
                        .append(gxRads).append(',')
                        .append(gyRads).append(',')
                        .append(gzRads).append(',')
                        .append(rawGx).append(',')
                        .append(rawGy).append(',')
                        .append(rawGz).append(',')
                        .append(gxDps).append(',')
                        .append(gyDps).append(',')
                        .append(gzDps).append(',')
                        .append(gps.speedKmh).append(',')
                        .append(gps.speedMps).append(',')
                        .append(gps.lat).append(',')
                        .append(gps.lon).append(',')
                        .append(gps.altitudeM).append(',')
                        .append(gps.bearingDeg).append(',')
                        .append(gps.accuracyM).append(',')
                        .append(gps.gpsTimeMs)
                        .toString()

                    val slimLine = StringBuilder(96)
                        .append(timeStr).append(',')
                        .append(sensorNs).append(',')
                        .append(ax).append(',')
                        .append(ay).append(',')
                        .append(az).append(',')
                        .append(gps.speedKmh)
                        .toString()

                    if (!logQueue.offer(RawSampleLines(fullLine, slimLine))) {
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
                            hasGpsFix = gps.hasFix,
                            speedKmh = gps.speedKmh,
                            lat = gps.lat,
                            lon = gps.lon,
                            altitudeM = gps.altitudeM,
                            hasAltitude = gps.hasAltitude,
                            bearingDeg = gps.bearingDeg,
                            gpsAccuracyM = gps.accuracyM,
                            gpsTimeText = if (gps.gpsTimeMs > 0L) gpsTimeFormatter.format(Date(gps.gpsTimeMs)) else "",
                            ax = ax,
                            ay = ay,
                            az = az,
                            gxDps = gxDps,
                            gyDps = gyDps,
                            gzDps = gzDps,
                            actualHz = currentActualHz,
                            totalSamples = count,
                            droppedSamples = droppedSamples.get()
                        )
                    }
                } else {
                    if (epochMs - lastUiUpdateMs >= UI_UPDATE_INTERVAL_MS) {
                        lastUiUpdateMs = epochMs
                        _uiState.value = _uiState.value.copy(
                            hasGpsFix = gps.hasFix,
                            speedKmh = gps.speedKmh,
                            lat = gps.lat,
                            lon = gps.lon,
                            altitudeM = gps.altitudeM,
                            hasAltitude = gps.hasAltitude,
                            bearingDeg = gps.bearingDeg,
                            gpsAccuracyM = gps.accuracyM,
                            gpsTimeText = if (gps.gpsTimeMs > 0L) gpsTimeFormatter.format(Date(gps.gpsTimeMs)) else "",
                            ax = ax,
                            ay = ay,
                            az = az,
                            gxDps = gxDps,
                            gyDps = gyDps,
                            gzDps = gzDps
                        )
                    }
                }
            }
        }
    }

    override fun onLocationChanged(location: Location) {
        val mps = if (location.hasSpeed()) location.speed else 0f
        latestGps = GpsSnapshot(
            hasFix = true,
            speedMps = mps,
            speedKmh = mps * 3.6f,
            lat = location.latitude,
            lon = location.longitude,
            altitudeM = if (location.hasAltitude()) location.altitude else 0.0,
            hasAltitude = location.hasAltitude(),
            bearingDeg = if (location.hasBearing()) location.bearing else -1f,
            accuracyM = if (location.hasAccuracy()) location.accuracy else -1f,
            gpsTimeMs = location.time
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun writeRawLoop(rawStream: OutputStream, slimStream: OutputStream) {
        BufferedWriter(OutputStreamWriter(rawStream, Charsets.UTF_8), 64 * 1024).use { rawWriter ->
            BufferedWriter(OutputStreamWriter(slimStream, Charsets.UTF_8), 32 * 1024).use { slimWriter ->
                rawWriter.write(
                    "epoch_ms,date,time,sensor_ns,ax_x_long_mps2,ay_y_lat_mps2,az_z_vert_mps2,raw_ax_mps2,raw_ay_mps2,raw_az_mps2,wx_wd_mps2,wy_wd_mps2,wz_wb_mps2,gx_roll_rads,gy_pitch_rads,gz_yaw_rads,raw_gx_rads,raw_gy_rads,raw_gz_rads,gx_roll_dps,gy_pitch_dps,gz_yaw_dps,speed_kmh,speed_mps,lat,lon,alt_m,bearing_deg,gps_acc_m,gps_time_ms\n"
                )
                slimWriter.write(
                    "time,sensor_ns,ax_x_long_mps2,ay_y_lat_mps2,az_z_vert_mps2,speed_kmh\n"
                )
                var linesSinceFlush = 0
                while (isRecording.get() || logQueue.isNotEmpty()) {
                    val sample = logQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    rawWriter.write(sample.fullLine)
                    rawWriter.newLine()
                    slimWriter.write(sample.slimLine)
                    slimWriter.newLine()
                    linesSinceFlush++
                    if (linesSinceFlush >= 400) {
                        rawWriter.flush()
                        slimWriter.flush()
                        linesSinceFlush = 0
                    }
                }
                rawWriter.flush()
                slimWriter.flush()
            }
        }
    }

    private fun writeComfortLoop(outputStream: OutputStream) {
        BufferedWriter(OutputStreamWriter(outputStream, Charsets.UTF_8), 16 * 1024).use { writer ->
            writer.write(
                "block_idx,date,time,speed_kmh,lat,lon,alt_m,bearing_deg,gps_acc_m,cc_x_wd,cc_y_wd,cc_z_wb,p95_x_wd,p95_y_wd,p95_z_wb,nmv_5s,nmv_cum,grade\n"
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
