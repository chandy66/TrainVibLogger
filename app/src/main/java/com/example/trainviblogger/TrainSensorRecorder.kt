package com.example.trainviblogger

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    val actualHz: Int = 0,
    val maxSupportedHz: Int = 0,
    val totalSamples: Long = 0L,
    val droppedSamples: Long = 0L,
    val savedFilePath: String = ""
)

class TrainSensorRecorder(private val context: Context) : SensorEventListener, LocationListener {

    companion object {
        private const val TARGET_HZ = 500
        private const val SAMPLING_PERIOD_US = 1_000_000 / TARGET_HZ // 2000 us
        private const val UI_UPDATE_INTERVAL_MS = 100L               // UI는 10Hz로만 갱신
        private const val QUEUE_CAPACITY = 50_000
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var writerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val isRecording = AtomicBoolean(false)
    private val logQueue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private val totalSamples = AtomicLong(0L)
    private val droppedSamples = AtomicLong(0L)

    @Volatile
    private var latestGps = GpsSnapshot()

    private var lastUiUpdateMs = 0L
    private var hzWindowStartNs = 0L
    private var hzWindowCount = 0
    private var currentActualHz = 0
    private var currentFilePath = ""

    private val _uiState = MutableStateFlow(
        TelemetryUiState(maxSupportedHz = computeMaxSupportedHz())
    )
    val uiState: StateFlow<TelemetryUiState> = _uiState.asStateFlow()

    private fun computeMaxSupportedHz(): Int {
        val minDelayUs = accelerometer?.minDelay ?: return 0
        return if (minDelayUs > 0) (1_000_000 / minDelayUs) else 0
    }

    @SuppressLint("MissingPermission")
    fun startRecording() {
        if (isRecording.get() || accelerometer == null) return

        totalSamples.set(0L)
        droppedSamples.set(0L)
        logQueue.clear()
        hzWindowStartNs = 0L
        hzWindowCount = 0
        currentActualHz = 0
        lastUiUpdateMs = 0L

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        outDir.mkdirs()
        val outFile = File(outDir, "train_500hz_$timestamp.csv")
        currentFilePath = outFile.absolutePath

        isRecording.set(true)

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TrainVibLogger::RecorderWakeLock"
        ).apply { acquire(4 * 60 * 60 * 1000L) }

        writerThread = Thread({
            writeLoop(outFile)
        }, "CsvWriterThread").apply { start() }

        sensorThread = HandlerThread("Accel500HzThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        sensorHandler = Handler(sensorThread!!.looper)

        sensorManager.registerListener(
            this,
            accelerometer,
            SAMPLING_PERIOD_US,
            0,
            sensorHandler
        )

        if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                500L,
                0f,
                this,
                sensorThread!!.looper
            )
        }

        _uiState.value = _uiState.value.copy(
            isRecording = true,
            savedFilePath = currentFilePath
        )
    }

    fun stopRecording() {
        if (!isRecording.compareAndSet(true, false)) return

        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)

        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null

        writerThread?.join(3000L)
        writerThread = null

        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null

        _uiState.value = _uiState.value.copy(isRecording = false)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isRecording.get() || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        val sensorNs = event.timestamp
        val epochMs = System.currentTimeMillis()
        val gps = latestGps

        val line = StringBuilder(128)
            .append(epochMs).append(',')
            .append(sensorNs).append(',')
            .append(ax).append(',')
            .append(ay).append(',')
            .append(az).append(',')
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

    private fun writeLoop(outFile: File) {
        BufferedWriter(FileWriter(outFile, false), 64 * 1024).use { writer ->
            writer.write("epoch_ms,sensor_ns,ax_mps2,ay_mps2,az_mps2,speed_kmh,speed_mps,lat,lon,gps_acc_m,gps_time_ms\n")
            while (isRecording.get() || logQueue.isNotEmpty()) {
                val line = logQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                writer.write(line)
                writer.newLine()
            }
            writer.flush()
        }
    }
}
