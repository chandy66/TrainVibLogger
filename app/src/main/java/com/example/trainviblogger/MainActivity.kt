package com.example.trainviblogger

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class MainActivity : ComponentActivity() {

    private lateinit var recorder: TrainSensorRecorder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        recorder = TrainSensorRecorder(applicationContext)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    TrainLoggerScreen(recorder)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        recorder.startMonitoring()
    }

    override fun onStop() {
        super.onStop()
        recorder.stopMonitoring()
    }

    override fun onDestroy() {
        super.onDestroy()
        recorder.release()
    }
}

private fun gradeBadgeColor(grade: En12299Grade): Color = when (grade) {
    En12299Grade.WAITING -> Color(0xFF607D8B)
    En12299Grade.VERY_COMFORTABLE -> Color(0xFF2E7D32)
    En12299Grade.COMFORTABLE -> Color(0xFF0277BD)
    En12299Grade.MEDIUM -> Color(0xFFEF6C00)
    En12299Grade.UNCOMFORTABLE -> Color(0xFFD84315)
    En12299Grade.VERY_UNCOMFORTABLE -> Color(0xFFB71C1C)
}

private fun DrawScope.drawArrow(
    start: Offset,
    end: Offset,
    color: Color,
    strokeWidth: Float,
    headLength: Float = 22f,
    headAngleRad: Double = 0.48
) {
    drawLine(
        color = color,
        start = start,
        end = end,
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
    val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
    val left = Offset(
        x = (end.x - headLength * cos(angle - headAngleRad)).toFloat(),
        y = (end.y - headLength * sin(angle - headAngleRad)).toFloat()
    )
    val right = Offset(
        x = (end.x - headLength * cos(angle + headAngleRad)).toFloat(),
        y = (end.y - headLength * sin(angle + headAngleRad)).toFloat()
    )
    val path = Path().apply {
        moveTo(end.x, end.y)
        lineTo(left.x, left.y)
        lineTo(right.x, right.y)
        close()
    }
    drawPath(path = path, color = color)
}

@Composable
fun ForwardDirectionBanner() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = Color(0xFF1565C0),
                shape = RoundedCornerShape(10.dp)
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Canvas(modifier = Modifier.size(20.dp)) {
                val cx = size.width / 2f
                drawArrow(
                    start = Offset(cx, size.height * 0.9f),
                    end = Offset(cx, size.height * 0.1f),
                    color = Color.White,
                    strokeWidth = 5f,
                    headLength = 15f
                )
            }
            Text(
                text = "측정 진행방향 (+X 전후) · 스마트폰 상단을 앞으로",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
            Canvas(modifier = Modifier.size(20.dp)) {
                val cx = size.width / 2f
                drawArrow(
                    start = Offset(cx, size.height * 0.9f),
                    end = Offset(cx, size.height * 0.1f),
                    color = Color.White,
                    strokeWidth = 5f,
                    headLength = 15f
                )
            }
        }
    }
}

@Composable
fun MeasurementDirectionCard(ax: Float, ay: Float, az: Float) {
    val axisXColor = Color(0xFF1565C0) // +X 전후 (파랑)
    val axisYColor = Color(0xFF2E7D32) // +Y 좌우 (초록)
    val axisZColor = Color(0xFFEF6C00) // +Z 상하 (주황)
    val vectorColor = Color(0xFFD32F2F) // 실시간 수평 가속도 벡터 (빨강)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "측정 방향 화살표 (열차 좌표계)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "풀스케일 ±2.0 m/s²",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 상단 +X 진행방향 라벨
            Text(
                text = "▲ +X 전후 (열차 진행방향)",
                color = axisXColor,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            // 중앙 3축 화살표 다이어그램 + 좌/우 라벨
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "◀ +Y\n좌측",
                    color = axisYColor,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(56.dp)
                )

                Canvas(
                    modifier = Modifier
                        .size(168.dp)
                        .padding(4.dp)
                ) {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val radius = size.minDimension / 2f - 8f
                    val center = Offset(cx, cy)

                    // 기준 동심원 (1.0 m/s², 2.0 m/s²)
                    drawCircle(
                        color = Color(0xFFB0BEC5),
                        radius = radius,
                        center = center,
                        style = Stroke(width = 2.5f)
                    )
                    drawCircle(
                        color = Color(0xFFCFD8DC),
                        radius = radius * 0.5f,
                        center = center,
                        style = Stroke(
                            width = 2f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                        )
                    )

                    // 음의 축 보조선 (-X 후방, -Y 우측)
                    drawLine(
                        color = Color(0xFF90A4AE),
                        start = center,
                        end = Offset(cx, cy + radius),
                        strokeWidth = 3f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                    )
                    drawLine(
                        color = Color(0xFF90A4AE),
                        start = center,
                        end = Offset(cx + radius, cy),
                        strokeWidth = 3f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                    )

                    // +X 전후(진행방향) 화살표 (위쪽)
                    drawArrow(
                        start = center,
                        end = Offset(cx, cy - radius),
                        color = axisXColor,
                        strokeWidth = 7f,
                        headLength = 24f
                    )

                    // +Y 좌우(좌측) 화살표 (왼쪽)
                    drawArrow(
                        start = center,
                        end = Offset(cx - radius, cy),
                        color = axisYColor,
                        strokeWidth = 6f,
                        headLength = 20f
                    )

                    // +Z 상하(화면 위 방향) 기호 (⊙)
                    drawCircle(
                        color = Color.White,
                        radius = 12f,
                        center = center
                    )
                    drawCircle(
                        color = axisZColor,
                        radius = 12f,
                        center = center,
                        style = Stroke(width = 3.5f)
                    )
                    drawCircle(
                        color = axisZColor,
                        radius = 4f,
                        center = center
                    )

                    // 실시간 수평 가속도 벡터 (X: 위/아래, Y: 왼/오른쪽, ±2.0 m/s² 기준)
                    val maxAccel = 2.0f
                    val mag = hypot(ax.toDouble(), ay.toDouble()).toFloat()
                    if (mag > 0.05f) {
                        val scale = (mag / maxAccel).coerceAtMost(1.0f)
                        val vx = -(ay / mag) * scale * radius
                        val vy = -(ax / mag) * scale * radius
                        val tip = Offset(cx + vx, cy + vy)
                        if (scale * radius > 16f) {
                            drawArrow(
                                start = center,
                                end = tip,
                                color = vectorColor,
                                strokeWidth = 5f,
                                headLength = 16f
                            )
                        } else {
                            drawLine(
                                color = vectorColor,
                                start = center,
                                end = tip,
                                strokeWidth = 5f,
                                cap = StrokeCap.Round
                            )
                            drawCircle(
                                color = vectorColor,
                                radius = 7f,
                                center = tip
                            )
                        }
                    }
                }

                Text(
                    text = "-Y ▶\n우측",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(56.dp)
                )
            }

            // 하단 -X 후방 라벨
            Text(
                text = "▼ -X (후방)",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

            Text(
                text = String.format(
                    Locale.US,
                    "⊙ +Z 상하(화면 위): %+.3f m/s²   |   실시간 빨간 화살표: 수평 가속도 방향",
                    az
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun TrainLoggerScreen(recorder: TrainSensorRecorder) {
    val context = LocalContext.current
    val state by recorder.uiState.collectAsState()

    var currentDateTimeText by remember { mutableStateOf("") }
    var elapsedText by remember { mutableStateOf("00:00:00") }

    LaunchedEffect(state.isRecording, state.recordingStartMs) {
        val formatter = SimpleDateFormat("yyyy-MM-dd (E) HH:mm:ss", Locale.KOREA)
        while (true) {
            val now = System.currentTimeMillis()
            currentDateTimeText = formatter.format(Date(now))
            if (state.isRecording && state.recordingStartMs > 0L) {
                val sec = ((now - state.recordingStartMs) / 1000L).coerceAtLeast(0L)
                val h = sec / 3600
                val m = (sec % 3600) / 60
                val s = sec % 60
                elapsedText = String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
            } else if (!state.isRecording && state.recordingStartMs == 0L) {
                elapsedText = "00:00:00"
            }
            delay(1000L)
        }
    }

    var hasLocationPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        hasLocationPermission = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (hasLocationPermission) {
            recorder.startRecording()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 0. 최상단 측정 진행방향 화살표 배너
        ForwardDirectionBanner()

        // 1. 제목 및 날짜/시간 표시 영역
        Text(
            text = "열차 속도 · 승차감(EN 12299) 로거",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "현재 일시: $currentDateTimeText",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (state.recordingStartTimeText.isNotEmpty()) {
                    val statusLabel = if (state.isRecording) "측정 중" else "최근 측정"
                    Text(
                        text = "$statusLabel 시작: ${state.recordingStartTimeText}  (경과: $elapsedText)",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    Text(
                        text = "측정 대기 중 (400Hz · 가속도/자이로/GPS · EN 12299)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // 2. 측정 시작 / 0점 리셋 버튼 영역 (상단 배치)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    if (state.isRecording) {
                        recorder.stopRecording()
                    } else if (hasLocationPermission) {
                        recorder.startRecording()
                    } else {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    }
                },
                modifier = Modifier
                    .weight(1.7f)
                    .height(54.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isRecording)
                        MaterialTheme.colorScheme.error
                    else
                        MaterialTheme.colorScheme.primary
                )
            ) {
                Text(
                    text = if (state.isRecording) "측정 중지 · 저장" else "400Hz 측정 시작",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            FilledTonalButton(
                onClick = { recorder.resetCurrentToZero() },
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
            ) {
                Text(
                    text = "0점 리셋",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // 3. EN 12299 승차감 지수 (N_MV) 카드
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "EN 12299 승차감 지수 (N_MV)",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Box(
                        modifier = Modifier
                            .background(
                                color = gradeBadgeColor(state.comfortGrade),
                                shape = RoundedCornerShape(12.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = state.comfortGrade.labelKo,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Text(
                        text = if (state.en12299Blocks > 0)
                            String.format(Locale.US, "%.2f", state.nmvCum)
                        else
                            "--",
                        fontSize = 42.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = if (state.en12299Blocks > 0)
                                String.format(Locale.US, "최근 5초 N_MV: %.2f", state.nmv5s)
                            else if (state.isRecording)
                                "첫 5초 블록 수집 중..."
                            else
                                "측정 시작 시 5초마다 산출",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        val blockStatus = if (state.en12299Blocks >= En12299Processor.STANDARD_BLOCK_TARGET) {
                            "완료 블록: ${state.en12299Blocks} (5분 표준 충족)"
                        } else {
                            "완료 블록: ${state.en12299Blocks} / ${En12299Processor.STANDARD_BLOCK_TARGET} (5초 단위)"
                        }
                        Text(
                            text = blockStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                Text(
                    text = String.format(
                        Locale.US,
                        "5초 연속승차감(CC): X(전후)=%.3f  Y(좌우)=%.3f  Z(상하)=%.3f",
                        state.ccX, state.ccY, state.ccZ
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "95%% 분위수(P95): X=%.3f  Y=%.3f  Z=%.3f m/s²",
                        state.p95X, state.p95Y, state.p95Z
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "기준: <1.5 매우쾌적 | 1.5~2.5 쾌적 | 2.5~3.5 보통 | 3.5~4.5 불쾌 | ≥4.5 매우불쾌",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 4. 측정 방향 3축 화살표 및 실시간 수평 가속도 벡터 카드
        MeasurementDirectionCard(ax = state.ax, ay = state.ay, az = state.az)

        // 5. GPS 속도 및 위치 정보 카드
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("GPS 열차 속도 · 위치 정보", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = if (state.hasGpsFix) "수신 양호 (${state.gpsTimeText})" else "GPS 대기 중",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.hasGpsFix)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Text(
                    text = String.format(Locale.US, "%.1f km/h", state.speedKmh),
                    fontSize = 36.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))

                if (state.hasGpsFix) {
                    Text(
                        text = String.format(Locale.US, "위도(Lat): %.6f°   경도(Lon): %.6f°", state.lat, state.lon),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    val altText = if (state.hasAltitude)
                        String.format(Locale.US, "%.1f m", state.altitudeM)
                    else
                        "--"
                    val bearingText = if (state.bearingDeg >= 0f)
                        String.format(Locale.US, "%.1f°", state.bearingDeg)
                    else
                        "--"
                    val accText = if (state.gpsAccuracyM >= 0f)
                        String.format(Locale.US, "±%.1f m", state.gpsAccuracyM)
                    else
                        "--"
                    Text(
                        text = "고도: $altText   |   방위각: $bearingText   |   정확도: $accText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = "위도 / 경도 / 고도: GPS 신호 수신 대기 중",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 6. 3축 가속도 카드 (열차 표준 좌표계: X=전후, Y=좌우, Z=상하)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("3축 가속도 (m/s²)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = if (state.isZeroed) "영점 보정 적용됨" else "원본 값 (미보정)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.isZeroed)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(String.format(Locale.US, "X (전후·종): %+.4f", state.ax), fontSize = 17.sp)
                Text(String.format(Locale.US, "Y (좌우·횡): %+.4f", state.ay), fontSize = 17.sp)
                Text(String.format(Locale.US, "Z (상하·수직): %+.4f", state.az), fontSize = 17.sp)
                if (state.isZeroed) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "가속도 오프셋: X=%+.3f, Y=%+.3f, Z=%+.3f",
                            state.offsetX, state.offsetY, state.offsetZ
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 7. 3축 자이로센서 각속도 카드
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("3축 자이로 각속도 (°/s)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = if (state.hasGyroscope)
                            "최대 ${state.gyroMaxSupportedHz} Hz"
                        else
                            "자이로 센서 미지원",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (state.hasGyroscope) {
                    Text(String.format(Locale.US, "X (Roll · 전후축 회전): %+.2f °/s", state.gxDps), fontSize = 16.sp)
                    Text(String.format(Locale.US, "Y (Pitch · 좌우축 회전): %+.2f °/s", state.gyDps), fontSize = 16.sp)
                    Text(String.format(Locale.US, "Z (Yaw · 상하축 회전): %+.2f °/s", state.gzDps), fontSize = 16.sp)
                } else {
                    Text(
                        text = "이 단말기에는 하드웨어 자이로센서가 없습니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 8. 샘플링 상태 및 데이터 폴더 위치 카드
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("샘플링 상태 및 데이터 저장 위치", style = MaterialTheme.typography.labelLarge)
                Text("가속도 최대 지원: ${state.maxSupportedHz} Hz  |  실측: ${state.actualHz} Hz")
                Text("기록 샘플 수: ${state.totalSamples} (누락: ${state.droppedSamples})")

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = "데이터 저장 폴더",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = state.dataFolderDisplay,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                if (state.savedFileName.isNotEmpty()) {
                    Text(
                        text = "원본 400Hz 파일: ${state.savedFileName}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (state.savedComfortFileName.isNotEmpty()) {
                    Text(
                        text = "EN 12299 요약 파일: ${state.savedComfortFileName}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}
