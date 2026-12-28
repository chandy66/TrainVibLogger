package com.example.trainviblogger

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

@Composable
fun TrainLoggerScreen(recorder: TrainSensorRecorder) {
    val context = LocalContext.current
    val state by recorder.uiState.collectAsState()

    var currentDateTimeText by remember { mutableStateOf("") }
    var elapsedText by remember { mutableStateOf("00:00:00") }

    // 1초마다 현재 날짜/시간 및 측정 경과 시간 갱신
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
                        text = "측정 대기 중 (400Hz / EN 12299)",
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
                        "5초 연속승차감(CC): X(Wd)=%.3f  Y(Wd)=%.3f  Z(Wb)=%.3f m/s²",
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

        // 4. GPS 속도 카드
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("GPS 열차 속도", style = MaterialTheme.typography.labelLarge)
                Text(
                    text = String.format(Locale.US, "%.1f km/h", state.speedKmh),
                    fontSize = 36.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    text = if (state.gpsAccuracyM >= 0f)
                        String.format(Locale.US, "GPS 정확도: ±%.1f m", state.gpsAccuracyM)
                    else
                        "GPS 신호 수신 대기 중",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // 5. 3축 가속도 카드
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
                Text(String.format(Locale.US, "X (좌우·횡): %+.4f", state.ax), fontSize = 17.sp)
                Text(String.format(Locale.US, "Y (전후·종): %+.4f", state.ay), fontSize = 17.sp)
                Text(String.format(Locale.US, "Z (상하·수직): %+.4f", state.az), fontSize = 17.sp)
                if (state.isZeroed) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "기준 오프셋: X=%+.3f, Y=%+.3f, Z=%+.3f",
                            state.offsetX, state.offsetY, state.offsetZ
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 6. 샘플링 상태 및 데이터 폴더 위치 카드
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("샘플링 상태 및 데이터 저장 위치", style = MaterialTheme.typography.labelLarge)
                Text("단말기 최대 지원 주파수: ${state.maxSupportedHz} Hz")
                Text("실측 샘플링 레이트: ${state.actualHz} Hz")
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
