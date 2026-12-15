package org.publicphoneverifier.android

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ExecutionMeasurementTest {
    @Test fun atomicMeasurementStoreRoundTripsAllRequestedFields() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "execution-measurements-v1.json")
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
        var now = 10_000_000L
        val store = MeasurementStore(context) { now }
        store.append(sample(now, result = "확인 완료:ok"))
        val saved = store.readRecent().single()
        assertEquals(123L, saved.receivedBytes)
        assertEquals(4L, saved.httpRequestCount)
        assertEquals(80, saved.batteryStartPercent)
        assertEquals(79, saved.batteryEndPercent)
        assertEquals(397, saved.temperatureEndTenthsC)
        assertEquals(true, saved.chargingAtStart)
        assertEquals("확인 완료:ok", saved.result)
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
    }

    @Test fun storePrunesRecordsOlderThanSevenDays() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "execution-measurements-v1.json")
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
        val now = 20L * 24 * 60 * 60 * 1000
        val store = MeasurementStore(context) { now }
        store.append(sample(now - 8L * 24 * 60 * 60 * 1000, "오래됨"))
        store.append(sample(now - 1000, "최근"))
        assertEquals(listOf("최근"), store.readRecent().map { it.result })
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
    }

    @Test fun csvHasStableColumnsAndEscapesFields() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "execution-measurements-v1.json")
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
        val store = MeasurementStore(context) { 30_000_000L }
        store.append(sample(29_000_000L, "중단, \"충전기 제거\""))
        val csv = store.csv()
        assertTrue(csv.startsWith("started_at_utc,ended_at_utc,duration_ms,received_bytes,http_requests,"))
        assertTrue(csv.contains("\"중단, \"\"충전기 제거\"\"\""))
        assertTrue(csv.endsWith("\r\n"))
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
    }

    @Test fun dailySummaryShowsRunsBytesAndNetBatteryChange() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "execution-measurements-v1.json")
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
        val now = 40_000_000L
        val store = MeasurementStore(context) { now }
        store.append(sample(now - 3_600_000L))
        store.append(sample(now - 1_000L))
        val daily = store.summaryForToday(now)
        assertEquals(2, daily.runCount)
        assertEquals(246L, daily.receivedBytes)
        assertEquals(-1, daily.batteryChangePercentagePoints)
        file.delete(); File(context.filesDir, "execution-measurements-v1.json.bak").delete()
    }

    @Test fun textExportIncludesDailySummaryAndCertificateChain() {
        val saved = RecordStore.Saved(42, "a".repeat(64), "VERIFIED", 900, "TEE", "AQID", "c".repeat(64),
            "bitcoin-mainnet", "d".repeat(64))
        val chain = SavedCertificateChain(listOf(byteArrayOf(1, 2, 3)), "d".repeat(64))
        val body = MeasurementTextFormatter.format("started_at_utc,received_bytes\\r\\n", DailyMeasurementSummary(2, 246, -1), listOf(saved), chain)
        assertTrue(body.contains("오늘 작업 수: 2"))
        assertTrue(body.contains("오늘 받은 바이트 합계: 246"))
        assertTrue(body.contains("signatureBase64=AQID"))
        assertTrue(body.contains("certificateChainHash=${"d".repeat(64)}"))
        assertTrue(body.contains("certificate_1=AQID"))
    }

    private fun sample(time: Long, result: String = "검증 완료") = ExecutionMeasurement(
        startedAtMillis = time, endedAtMillis = time + 1000, durationMillis = 999,
        receivedBytes = 123, httpRequestCount = 4,
        batteryStartPercent = 80, batteryEndPercent = 79,
        temperatureStartTenthsC = 355, temperatureEndTenthsC = 397,
        chargingAtStart = true, chargingAtEnd = false, result = result
    )
}
