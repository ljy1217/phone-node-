package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal data class ExecutionMeasurement(
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val durationMillis: Long,
    val receivedBytes: Long,
    val httpRequestCount: Long,
    val batteryStartPercent: Int?,
    val batteryEndPercent: Int?,
    val temperatureStartTenthsC: Int?,
    val temperatureEndTenthsC: Int?,
    val chargingAtStart: Boolean?,
    val chargingAtEnd: Boolean?,
    val result: String,
    val chain: String = "",
    val cpuMillis: Long = 0,
    val height: Long? = null
) {
    init {
        require(startedAtMillis >= 0 && endedAtMillis >= startedAtMillis && durationMillis >= 0 && cpuMillis >= 0)
        require(receivedBytes >= 0 && httpRequestCount >= 0)
        require(batteryStartPercent == null || batteryStartPercent in 0..100)
        require(batteryEndPercent == null || batteryEndPercent in 0..100)
        require(result.isNotBlank())
    }
}

internal data class DailyMeasurementSummary(
    val runCount: Int,
    val receivedBytes: Long,
    /** First known start battery to last known end battery, in percentage points. */
    val batteryChangePercentagePoints: Int?,
    val cpuMillis: Long = 0,
    val durationMillis: Long = 0
)

internal class HttpMeasurement {
    private val requests = AtomicLong()
    private val bytes = AtomicLong()
    fun requestStarted() { requests.incrementAndGet() }
    fun responseReceived(count: Int) { if (count > 0) bytes.addAndGet(count.toLong()) }
    fun requests() = requests.get()
    fun receivedBytes() = bytes.get()
}

/**
 * One text line per check in one file per day, kept seven days. Appending a line costs far less
 * storage wear than rewriting all records; a line cut off by a crash is skipped when reading.
 */
internal class MeasurementStore(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val directory = File(context.filesDir, "measurements")

    fun readRecent(): List<ExecutionMeasurement> = synchronized(LOCK) {
        files().flatMap(::read).filter { it.endedAtMillis >= now() - RETENTION_MILLIS }.sortedBy { it.startedAtMillis }
    }

    fun append(record: ExecutionMeasurement): Unit = synchronized(LOCK) {
        directory.mkdirs()
        val oldest = day(now() - RETENTION_MILLIS).toString()
        files().filter { it.name.removeSuffix(SUFFIX) < oldest }.forEach { it.delete() }
        val file = File(directory, day(record.startedAtMillis).toString() + SUFFIX)
        if (file.length() > MAX_DAY_BYTES) return
        val cut = file.length() > 0 && !file.readText().endsWith("\n")
        FileOutputStream(file, true).use { it.write(((if (cut) "\n" else "") + encode(record) + "\n").toByteArray(Charsets.UTF_8)); it.fd.sync() }
    }

    fun summaryForToday(nowMillis: Long = now()): DailyMeasurementSummary = synchronized(LOCK) {
        summarize(read(File(directory, day(nowMillis).toString() + SUFFIX)))
    }

    fun latestToday(count: Int): List<ExecutionMeasurement> = synchronized(LOCK) { files().takeLast(2).flatMap(::read).takeLast(count).asReversed() }

    fun dailySummaries(): Map<LocalDate, DailyMeasurementSummary> = readRecent().groupBy { day(it.startedAtMillis) }.mapValues { summarize(it.value) }

    fun csv(): String {
        val header = listOf("started_at_utc", "ended_at_utc", "duration_ms", "received_bytes", "http_requests",
            "battery_start_percent", "battery_end_percent", "temperature_start_c", "temperature_end_c",
            "charging_start", "charging_end", "result", "chain", "cpu_ms", "height")
        return (listOf(header) + readRecent().map { it.csvValues() }).joinToString("\r\n") { row -> row.joinToString(",") { escapeCsv(it) } } + "\r\n"
    }

    private fun summarize(rows: List<ExecutionMeasurement>): DailyMeasurementSummary {
        val first = rows.firstNotNullOfOrNull { it.batteryStartPercent }
        val last = rows.asReversed().firstNotNullOfOrNull { it.batteryEndPercent }
        return DailyMeasurementSummary(rows.size, rows.sumOf { it.receivedBytes }, if (first != null && last != null) last - first else null,
            rows.sumOf { it.cpuMillis }, rows.sumOf { it.durationMillis })
    }

    private fun files() = directory.listFiles { f -> f.name.endsWith(SUFFIX) }?.sortedBy { it.name }.orEmpty()
    private fun read(file: File): List<ExecutionMeasurement> =
        if (!file.isFile) emptyList() else file.readLines().mapNotNull { line -> runCatching { parse(JSONObject(line)) }.getOrNull() }
    private fun day(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun ExecutionMeasurement.csvValues() = listOf(
        Instant.ofEpochMilli(startedAtMillis).toString(), Instant.ofEpochMilli(endedAtMillis).toString(),
        durationMillis.toString(), receivedBytes.toString(), httpRequestCount.toString(), batteryStartPercent?.toString().orEmpty(),
        batteryEndPercent?.toString().orEmpty(), celsius(temperatureStartTenthsC), celsius(temperatureEndTenthsC),
        chargingAtStart?.toString().orEmpty(), chargingAtEnd?.toString().orEmpty(), result, chain, cpuMillis.toString(), height?.toString().orEmpty()
    )
    private fun celsius(tenths: Int?) = tenths?.let { String.format(Locale.ROOT, "%.1f", it / 10.0) }.orEmpty()
    private fun escapeCsv(value: String) = if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' })
        "\"${value.replace("\"", "\"\"")}\"" else value

    private fun encode(r: ExecutionMeasurement) = JSONObject().put("start", r.startedAtMillis).put("end", r.endedAtMillis).put("ms", r.durationMillis)
        .put("bytes", r.receivedBytes).put("requests", r.httpRequestCount).putOpt("bat0", r.batteryStartPercent).putOpt("bat1", r.batteryEndPercent)
        .putOpt("temp0", r.temperatureStartTenthsC).putOpt("temp1", r.temperatureEndTenthsC).putOpt("chg0", r.chargingAtStart).putOpt("chg1", r.chargingAtEnd)
        .put("result", r.result).put("chain", r.chain).put("cpu", r.cpuMillis).putOpt("height", r.height).toString()

    private fun parse(j: JSONObject) = ExecutionMeasurement(j.getLong("start"), j.getLong("end"), j.getLong("ms"), j.getLong("bytes"), j.getLong("requests"),
        j.int("bat0"), j.int("bat1"), j.int("temp0"), j.int("temp1"), j.bool("chg0"), j.bool("chg1"), j.getString("result"), j.getString("chain"),
        j.getLong("cpu"), if (j.has("height")) j.getLong("height") else null)
    private fun JSONObject.int(key: String): Int? = if (has(key)) getInt(key) else null
    private fun JSONObject.bool(key: String): Boolean? = if (has(key)) getBoolean(key) else null

    companion object {
        private val LOCK = Any()
        private const val SUFFIX = ".jsonl"
        private const val RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_DAY_BYTES = 1_000_000L
    }
}

/**
 * Android does not tell an app its own battery share, and the level rises while charging. This is an
 * estimate from measured processor time and awake time with deliberately high power figures.
 */
internal object PowerEstimate {
    private const val CPU_WATTS = 1.5
    private const val AWAKE_WATTS = 0.4
    private const val CELL_VOLTS = 3.85
    private const val FALLBACK_MAH = 4_000.0

    fun percent(cpuMillis: Long, awakeMillis: Long, capacityMah: Double?): Double {
        val capacityJoules = (capacityMah?.takeIf { it in 1_000.0..20_000.0 } ?: FALLBACK_MAH) * 3.6 * CELL_VOLTS
        return (cpuMillis / 1000.0 * CPU_WATTS + awakeMillis / 1000.0 * AWAKE_WATTS) / capacityJoules * 100.0
    }

    /** Full capacity worked out from the charge counter; null when the phone does not report it. */
    fun capacityMah(context: Context): Double? = runCatching {
        val m = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val micro = m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val level = m.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (micro > 0 && level in 10..100) micro / 1000.0 / level * 100.0 else null
    }.getOrNull()
}

internal object MeasurementTextFormatter {
    fun format(csv: String, summary: DailyMeasurementSummary, records: List<RecordStore.Saved>, chain: SavedCertificateChain?, days: List<String> = emptyList()): String = buildString {
        appendLine("${StatusActivity.VERSION} 측정 기록·키 증명 내보내기")
        appendLine("오늘 작업 수: ${summary.runCount}")
        appendLine("오늘 받은 바이트 합계: ${summary.receivedBytes}")
        appendLine("오늘 배터리 변화(%p): ${summary.batteryChangePercentagePoints ?: "측정값 없음"}")
        if (days.isNotEmpty()) { appendLine(); appendLine("[하루 합계]"); days.forEach(::appendLine) }
        appendLine()
        appendLine("[최근 실행 측정 CSV]")
        append(csv)
        appendLine()
        appendLine("[서명된 확인 기록]")
        if (records.isEmpty()) appendLine("저장된 서명 기록 없음")
        records.forEach { saved ->
            appendLine("chain=${saved.chainIdentifier}")
            appendLine("slot=${saved.slot}")
            appendLine("blockHash=${saved.blockHash}")
            appendLine("status=${saved.status}")
            appendLine("keyKind=${saved.keyKind}")
            appendLine("canonicalHash=${saved.canonicalHash}")
            appendLine("canonicalBase64=${saved.canonical}")
            appendLine("signatureBase64=${saved.signature}")
            appendLine("certificateChainHash=${saved.certificateChainHash.ifBlank { "없음" }}")
            appendLine()
        }
        appendLine("[Android Key Attestation 인증서 체인: DER Base64]")
        if (chain == null) appendLine("인증서 체인 없음") else {
            appendLine("sha256=${chain.sha256}")
            chain.certificatesDer.forEachIndexed { index, certificate ->
                appendLine("certificate_${index + 1}=${java.util.Base64.getEncoder().encodeToString(certificate)}")
            }
        }
    }
}

/** Writes the export into the app cache and hands it to Android's share sheet; nothing is uploaded. */
internal class MeasurementExporter(private val context: Context) {
    fun text(): String {
        val store = MeasurementStore(context)
        val capacity = PowerEstimate.capacityMah(context)
        val records = ChainChoice.entries.mapNotNull { runCatching { RecordStore(context, it).read() }.getOrNull() }
        val days = store.dailySummaries().toSortedMap().map { (day, s) ->
            "$day 작업=${s.runCount} 바이트=${s.receivedBytes} 실행초=${s.durationMillis / 1000} CPU초=${s.cpuMillis / 1000} " +
                "추정전력=${Numbers.cut3(PowerEstimate.percent(s.cpuMillis, s.durationMillis, capacity))}% 배터리변화=${s.batteryChangePercentagePoints ?: "없음"}"
        } + "배터리 용량(mAh, 기기 보고): ${capacity?.toInt() ?: "모름"}"
        return MeasurementTextFormatter.format(store.csv(), store.summaryForToday(), records, runCatching { AttestationChainStore(context).read() }.getOrNull(), days)
    }

    fun createShareUri(): Uri {
        val directory = File(context.cacheDir, "measurement-exports").apply { mkdirs() }
        val file = File(directory, "pond-measurements.txt")
        file.writeText(text(), Charsets.UTF_8)
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
}
