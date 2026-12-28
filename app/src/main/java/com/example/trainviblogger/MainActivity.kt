package com.example.trainviblogger

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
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

    override fun onDestroy() {
        super.onDestroy()
        recorder.stopRecording()
    }
}

@Composable
fun TrainLoggerScreen(recorder: TrainSensorRecorder) {
    val context = LocalContext.current
    val state by recorder.uiState.collectAsState()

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
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "열차 속도 · 3축 진동 로거 (500Hz)",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("GPS 열차 속도", style = MaterialTheme.typography.labelLarge)
                Text(
                    text = String.format(Locale.US, "%.1f km/h", state.speedKmh),
                    fontSize = 44.sp,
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

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("3축 가속도 (m/s²)", style = MaterialTheme.typography.labelLarge)
                Text(String.format(Locale.US, "X (좌우): %+.4f", state.ax), fontSize = 18.sp)
                Text(String.format(Locale.US, "Y (전후): %+.4f", state.ay), fontSize = 18.sp)
                Text(String.format(Locale.US, "Z (상하): %+.4f", state.az), fontSize = 18.sp)
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("샘플링 상태", style = MaterialTheme.typography.labelLarge)
                Text("단말기 최대 지원 주파수: ${state.maxSupportedHz} Hz")
                Text("실측 샘플링 레이트: ${state.actualHz} Hz")
                Text("기록 샘플 수: ${state.totalSamples} (누락: ${state.droppedSamples})")
                if (state.savedFilePath.isNotEmpty()) {
                    Text(
                        text = "저장 경로: ${state.savedFilePath}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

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
                .fillMaxWidth()
                .height(56.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.isRecording)
                    MaterialTheme.colorScheme.error
                else
                    MaterialTheme.colorScheme.primary
            )
        ) {
            Text(
                text = if (state.isRecording) "측정 중지 및 CSV 저장" else "500Hz 측정 시작",
                fontSize = 18.sp
            )
        }
    }
}
