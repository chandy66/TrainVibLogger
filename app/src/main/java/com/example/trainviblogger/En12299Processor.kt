package com.example.trainviblogger

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * EN 12299:2009 승차감 등급
 */
enum class En12299Grade(val labelKo: String, val labelEn: String) {
    WAITING("측정 대기", "Waiting"),
    VERY_COMFORTABLE("매우 쾌적", "Very comfortable"),
    COMFORTABLE("쾌적", "Comfortable"),
    MEDIUM("보통", "Medium"),
    UNCOMFORTABLE("불쾌", "Uncomfortable"),
    VERY_UNCOMFORTABLE("매우 불쾌", "Very uncomfortable");

    companion object {
        fun fromNmv(nmv: Double): En12299Grade = when {
            nmv < 1.5 -> VERY_COMFORTABLE
            nmv < 2.5 -> COMFORTABLE
            nmv < 3.5 -> MEDIUM
            nmv < 4.5 -> UNCOMFORTABLE
            else -> VERY_UNCOMFORTABLE
        }
    }
}

/**
 * 1샘플 필터링 결과 (주파수 가중 가속도, m/s^2)
 */
data class WeightedSample(
    val wx: Double,
    val wy: Double,
    val wz: Double
)

/**
 * 5초 RMS 블록 완료 시 산출되는 EN 12299 승차감 지표
 */
data class En12299BlockSummary(
    val blockIndex: Int,
    val ccX: Double,       // 최근 5초 X축(좌우) Wd 가중 RMS (m/s^2)
    val ccY: Double,       // 최근 5초 Y축(전후) Wd 가중 RMS (m/s^2)
    val ccZ: Double,       // 최근 5초 Z축(상하) Wb 가중 RMS (m/s^2)
    val p95X: Double,      // 누적 X축 95백분위수 (m/s^2)
    val p95Y: Double,      // 누적 Y축 95백분위수 (m/s^2)
    val p95Z: Double,      // 누적 Z축 95백분위수 (m/s^2)
    val nmv5s: Double,     // 최근 5초 순간 승차감 지수
    val nmvCum: Double,    // 누적 EN 12299 평균 승차감 지수 (N_MV)
    val grade: En12299Grade
)

/**
 * Direct Form II Transposed 2차 IIR 바이쿼드 필터
 */
private class BiquadSection(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    companion object {
        /**
         * 아날로그 전달함수 H(s) = (b2*s^2 + b1*s + b0) / (a2*s^2 + a1*s + a0) 를
         * 쌍선형 변환(Bilinear / Tustin Transform)으로 디지털 바이쿼드 계수로 변환
         */
        fun fromAnalog(
            b2: Double, b1: Double, b0: Double,
            a2: Double, a1: Double, a0: Double,
            fs: Double
        ): BiquadSection {
            val k = 2.0 * fs
            val k2 = k * k
            val num0 = b2 * k2 + b1 * k + b0
            val num1 = -2.0 * b2 * k2 + 2.0 * b0
            val num2 = b2 * k2 - b1 * k + b0
            val den0 = a2 * k2 + a1 * k + a0
            val den1 = -2.0 * a2 * k2 + 2.0 * a0
            val den2 = a2 * k2 - a1 * k + a0
            return BiquadSection(
                b0 = num0 / den0,
                b1 = num1 / den0,
                b2 = num2 / den0,
                a1 = den1 / den0,
                a2 = den2 / den0
            )
        }
    }
}

private class CascadedFilter(private val sections: List<BiquadSection>) {
    fun process(x: Double): Double {
        var v = x
        for (sec in sections) {
            v = sec.process(v)
        }
        return v
    }

    fun reset() {
        for (sec in sections) {
            sec.reset()
        }
    }
}

/**
 * EN 12299:2009 표준(간이법 Mean Comfort N_MV 및 연속 승차감 C_C) 실시간 처리기
 *
 * - 수평축(X 좌우, Y 전후): Wd 주파수 가중 필터
 *   (f1=0.4Hz, f2=100Hz, Q1=Q2=1/sqrt(2), f3=f4=2.0Hz, Q4=0.63)
 * - 수직축(Z 상하): Wb 주파수 가중 필터 (EN 12299 / ISO 2631-4)
 *   (f1=0.4Hz, f2=100Hz, Q1=Q2=1/sqrt(2), f3=f4=16Hz, Q4=0.55, f5=2.5Hz, Q5=0.90, f6=4.0Hz, Q6=0.95, K=0.4)
 * - 5초 단위 RMS 산출 → 각 축 95백분위수(P95) → N_MV = 6 * sqrt(aXP95^2 + aYP95^2 + aZP95^2)
 */
class En12299Processor(samplingRateHz: Double = 400.0) {

    companion object {
        const val STANDARD_BLOCK_DURATION_NS = 5_000_000_000L // 5초
        const val STANDARD_BLOCK_TARGET = 60                  // 5분 = 5초 x 60블록
    }

    private val fs: Double = samplingRateHz.coerceAtLeast(100.0)

    private val filterX = createWdFilter(fs)
    private val filterY = createWdFilter(fs)
    private val filterZ = createWbFilter(fs)

    // 첫 샘플 기준 DC 오프셋 제거(중력 가속도에 의한 필터 초기 과도응답 방지)
    private var hasBaseline = false
    private var baseX = 0.0
    private var baseY = 0.0
    private var baseZ = 0.0

    // 현재 5초 블록 누적 변수
    private var blockStartNs = 0L
    private var sumSqX = 0.0
    private var sumSqY = 0.0
    private var sumSqZ = 0.0
    private var blockSampleCount = 0

    // 완료된 5초 RMS 이력
    private val rmsXHistory = ArrayList<Double>(128)
    private val rmsYHistory = ArrayList<Double>(128)
    private val rmsZHistory = ArrayList<Double>(128)

    var lastSummary: En12299BlockSummary? = null
        private set

    fun reset() {
        filterX.reset()
        filterY.reset()
        filterZ.reset()
        hasBaseline = false
        baseX = 0.0
        baseY = 0.0
        baseZ = 0.0
        blockStartNs = 0L
        sumSqX = 0.0
        sumSqY = 0.0
        sumSqZ = 0.0
        blockSampleCount = 0
        rmsXHistory.clear()
        rmsYHistory.clear()
        rmsZHistory.clear()
        lastSummary = null
    }

    /**
     * 원본 3축 가속도(m/s^2)와 센서 타임스탬프(ns)를 입력받아
     * (1) 가중 가속도 샘플을 반환하고
     * (2) 5초 블록이 완료될 때마다 EN 12299 승차감 요약을 함께 반환
     */
    fun processSample(
        rawAx: Double,
        rawAy: Double,
        rawAz: Double,
        sensorNs: Long
    ): Pair<WeightedSample, En12299BlockSummary?> {
        if (!hasBaseline) {
            baseX = rawAx
            baseY = rawAy
            baseZ = rawAz
            hasBaseline = true
            blockStartNs = sensorNs
        }

        val wx = filterX.process(rawAx - baseX)
        val wy = filterY.process(rawAy - baseY)
        val wz = filterZ.process(rawAz - baseZ)

        sumSqX += wx * wx
        sumSqY += wy * wy
        sumSqZ += wz * wz
        blockSampleCount++

        var completedSummary: En12299BlockSummary? = null
        val elapsedNs = sensorNs - blockStartNs
        if (elapsedNs >= STANDARD_BLOCK_DURATION_NS && blockSampleCount > 0) {
            completedSummary = finalizeCurrentBlock()
            blockStartNs = sensorNs
        }

        return Pair(WeightedSample(wx, wy, wz), completedSummary)
    }

    /**
     * 측정 종료 시 아직 5초가 채 안 되었더라도 2초 이상 쌓인 마지막 구간이 있고
     * 완료된 블록이 하나도 없는 경우(짧은 테스트 측정) 결과 산출 지원
     */
    fun flushIfNoBlocksYet(minSamples: Int = 200): En12299BlockSummary? {
        if (rmsXHistory.isEmpty() && blockSampleCount >= minSamples) {
            return finalizeCurrentBlock()
        }
        return lastSummary
    }

    private fun finalizeCurrentBlock(): En12299BlockSummary {
        val n = blockSampleCount.toDouble()
        val ccX = sqrt(sumSqX / n)
        val ccY = sqrt(sumSqY / n)
        val ccZ = sqrt(sumSqZ / n)

        sumSqX = 0.0
        sumSqY = 0.0
        sumSqZ = 0.0
        blockSampleCount = 0

        rmsXHistory.add(ccX)
        rmsYHistory.add(ccY)
        rmsZHistory.add(ccZ)

        val p95X = percentile95(rmsXHistory)
        val p95Y = percentile95(rmsYHistory)
        val p95Z = percentile95(rmsZHistory)

        val nmv5s = 6.0 * sqrt(ccX * ccX + ccY * ccY + ccZ * ccZ)
        val nmvCum = 6.0 * sqrt(p95X * p95X + p95Y * p95Y + p95Z * p95Z)
        val grade = En12299Grade.fromNmv(nmvCum)

        val summary = En12299BlockSummary(
            blockIndex = rmsXHistory.size,
            ccX = ccX,
            ccY = ccY,
            ccZ = ccZ,
            p95X = p95X,
            p95Y = p95Y,
            p95Z = p95Z,
            nmv5s = nmv5s,
            nmvCum = nmvCum,
            grade = grade
        )
        lastSummary = summary
        return summary
    }

    private fun percentile95(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        if (values.size == 1) return values[0]
        val sorted = values.sorted()
        val pos = 0.95 * (sorted.size - 1)
        val low = floor(pos).toInt()
        val high = ceil(pos).toInt()
        if (low == high) return sorted[low]
        val frac = pos - low
        return sorted[low] + frac * (sorted[high] - sorted[low])
    }

    private fun createBandLimitSections(fs: Double): List<BiquadSection> {
        val q = 1.0 / sqrt(2.0)
        // High-pass f1 = 0.4 Hz
        val w1 = 2.0 * PI * 0.4
        val hh = BiquadSection.fromAnalog(
            b2 = 1.0, b1 = 0.0, b0 = 0.0,
            a2 = 1.0, a1 = w1 / q, a0 = w1 * w1,
            fs = fs
        )
        // Low-pass f2 = 100 Hz (안전하게 Nyquist 미만으로 클램프 + 주파수 사전 왜곡 보정)
        val f2Safe = min(100.0, fs * 0.45)
        val f2Prewarped = (fs / PI) * tan(PI * f2Safe / fs)
        val w2 = 2.0 * PI * f2Prewarped
        val hl = BiquadSection.fromAnalog(
            b2 = 0.0, b1 = 0.0, b0 = w2 * w2,
            a2 = 1.0, a1 = w2 / q, a0 = w2 * w2,
            fs = fs
        )
        return listOf(hh, hl)
    }

    private fun createWdFilter(fs: Double): CascadedFilter {
        val sections = ArrayList(createBandLimitSections(fs))
        // Acceleration-velocity transition: f3 = 2.0 Hz, f4 = 2.0 Hz, Q4 = 0.63
        val w3 = 2.0 * PI * 2.0
        val w4 = 2.0 * PI * 2.0
        val q4 = 0.63
        val ht = BiquadSection.fromAnalog(
            b2 = 0.0, b1 = (w4 * w4) / w3, b0 = w4 * w4,
            a2 = 1.0, a1 = w4 / q4, a0 = w4 * w4,
            fs = fs
        )
        sections.add(ht)
        return CascadedFilter(sections)
    }

    private fun createWbFilter(fs: Double): CascadedFilter {
        val sections = ArrayList(createBandLimitSections(fs))
        // Acceleration-velocity transition: f3 = 16 Hz, f4 = 16 Hz, Q4 = 0.55
        val w3 = 2.0 * PI * 16.0
        val w4 = 2.0 * PI * 16.0
        val q4 = 0.55
        val ht = BiquadSection.fromAnalog(
            b2 = 0.0, b1 = (w4 * w4) / w3, b0 = w4 * w4,
            a2 = 1.0, a1 = w4 / q4, a0 = w4 * w4,
            fs = fs
        )
        sections.add(ht)

        // Upward step: f5 = 2.5 Hz, Q5 = 0.90, f6 = 4.0 Hz, Q6 = 0.95, K = 0.4
        val w5 = 2.0 * PI * 2.5
        val q5 = 0.90
        val w6 = 2.0 * PI * 4.0
        val q6 = 0.95
        val kGain = 0.4 * (w6 / w5) * (w6 / w5)
        val hs = BiquadSection.fromAnalog(
            b2 = kGain * 1.0, b1 = kGain * (w5 / q5), b0 = kGain * (w5 * w5),
            a2 = 1.0, a1 = w6 / q6, a0 = w6 * w6,
            fs = fs
        )
        sections.add(hs)
        return CascadedFilter(sections)
    }
}
