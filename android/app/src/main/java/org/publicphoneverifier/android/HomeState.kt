package org.publicphoneverifier.android

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object Numbers {
    /** At most three decimals, cut off and never rounded up. */
    fun cut3(value: Double): String = BigDecimal.valueOf(value).setScale(3, RoundingMode.DOWN).stripTrailingZeros().toPlainString()
    fun grouped(value: Long): String = String.format(Locale.KOREA, "%,d", value)
    fun clock(millis: Long): String = (millis.coerceAtLeast(0) / 1000).let { String.format(Locale.ROOT, "%02d:%02d:%02d", it / 3600, it / 60 % 60, it % 60) }
    fun data(bytes: Long): String = when {
        bytes < 1_000 -> "$bytes B"
        bytes < 1_000_000 -> cut3(bytes / 1_000.0) + " KB"
        else -> cut3(bytes / 1_000_000.0) + " MB"
    }
}

internal enum class Light { GREEN, BLUE, GRAY, RED }
internal data class ChainRow(val chain: ChainChoice, val on: Boolean, val light: Light, val headline: String, val detail: String, val time: String)
internal data class RecentRow(val light: Light, val title: String, val detail: String, val time: String)

/** Everything the screen shows. Values that do not exist yet say so; nothing is made up. */
internal data class HomeState(
    val phone: String, val date: String, val time: String,
    val reward: String, val members: String,
    val selected: ChainRow,
    val temperature: String, val battery: String, val power: String, val runTime: String,
    val nodeNumber: String, val joinedAt: String, val joinedFor: String, val verified: String,
    val recent: List<RecentRow>, val chains: List<ChainRow>,
    val auto: Boolean, val todayRuns: String, val todayBytes: String, val keyKind: String, val keyProof: String, val version: String
) {
    data class Input(
        val now: Long, val phone: String, val version: String, val ready: WifiReadiness, val battery: BatteryReading, val auto: Boolean,
        val selected: ChainChoice, val enabled: List<ChainChoice>, val running: ChainChoice?, val chains: Map<ChainChoice, NodeStatusStore.Chain>,
        val totals: NodeStatusStore.Totals, val today: DailyMeasurementSummary, val capacityMah: Double?, val recent: List<ExecutionMeasurement>,
        val nodeNumber: String?, val keyKind: String, val keyProof: String
    )

    companion object {
        /** There is no reward or member count until nodes really take part, so the space is kept and labelled. */
        const val PREPARING = "준비 중"
        private const val FRESH_MILLIS = 60 * 60 * 1000L

        fun from(i: Input): HomeState {
            val rows = ChainChoice.entries.map { row(i, it) }
            return HomeState(
                phone = i.phone, date = stamp("yyyy-MM-dd (E)", i.now), time = stamp("HH:mm", i.now),
                reward = PREPARING, members = PREPARING, selected = rows.first { it.chain == i.selected },
                temperature = i.battery.temperatureTenthsC?.let { Numbers.cut3(it / 10.0) + "°C" } ?: "모름",
                battery = i.battery.percent?.let { "$it%" } ?: "모름",
                power = if (i.today.runCount == 0) "측정 중" else "약 " + Numbers.cut3(PowerEstimate.percent(i.today.cpuMillis, i.today.durationMillis, i.capacityMah)) + "%",
                runTime = Numbers.clock(i.totals.runMillis),
                nodeNumber = i.nodeNumber ?: "첫 확인 뒤", joinedAt = if (i.totals.firstRunAt == 0L) "시작 전" else stamp("yyyy-MM-dd HH:mm", i.totals.firstRunAt),
                joinedFor = if (i.totals.firstRunAt == 0L) "00:00:00" else Numbers.clock(i.now - i.totals.firstRunAt),
                verified = Numbers.grouped(i.totals.verified) + " 건", recent = i.recent.take(3).map(::recent), chains = rows, auto = i.auto,
                todayRuns = Numbers.grouped(i.today.runCount.toLong()) + " 번", todayBytes = Numbers.data(i.today.receivedBytes),
                keyKind = i.keyKind, keyProof = i.keyProof, version = i.version
            )
        }

        private fun row(i: Input, chain: ChainChoice): ChainRow {
            val s = i.chains.getValue(chain)
            val on = chain in i.enabled
            val block = s.height?.let { "최근 확인 블록 ${Numbers.grouped(it)}" }
            val time = if (s.lastAt == 0L) "기록 없음" else stamp("MM-dd HH:mm", s.lastAt)
            fun make(light: Light, headline: String, detail: String) = ChainRow(chain, on, light, headline, detail, time)
            return when {
                !on || !i.auto -> make(Light.GRAY, "꺼짐", block ?: "설정에서 켤 수 있습니다.")
                i.running == chain -> make(Light.BLUE, "지금 확인 중", block ?: "공개 증거를 내려받아 확인합니다.")
                !i.ready.ready -> make(Light.GRAY, "대기 중", waiting(i.ready))
                s.outcome == RunOutcome.MISMATCH -> make(Light.RED, "값 불일치", ReasonText.of(s.reason))
                s.verifiedAt > 0 && i.now - s.verifiedAt <= FRESH_MILLIS -> make(Light.GREEN, "자동 검증 중", block ?: "새로 확정된 블록을 기다립니다.")
                s.outcome == RunOutcome.FAILED -> make(Light.GRAY, "다시 확인 예정", ReasonText.of(s.reason))
                else -> make(Light.BLUE, "확인 준비 중", block ?: "곧 첫 확인을 시작합니다.")
            }
        }

        fun waiting(r: WifiReadiness) = when {
            !r.charging && !r.wifi -> "충전기와 와이파이를 연결하면 시작합니다."
            !r.charging -> "충전기를 연결하면 시작합니다."
            !r.wifi || !r.unmetered -> "와이파이를 연결하면 시작합니다."
            else -> "배터리가 15%를 넘으면 시작합니다."
        }

        private fun recent(m: ExecutionMeasurement): RecentRow {
            val name = runCatching { ChainChoice.valueOf(m.chain).label }.getOrDefault("체인")
            val outcome = runCatching { RunOutcome.valueOf(m.result.substringBefore(':')) }.getOrDefault(RunOutcome.FAILED)
            val reason = m.result.substringAfter(':')
            val time = stamp("yyyy-MM-dd HH:mm", m.endedAtMillis)
            return when (outcome) {
                RunOutcome.VERIFIED -> RecentRow(Light.GREEN, "$name 블록 증거 확인", "블록 ${m.height?.let(Numbers::grouped) ?: "-"} 증거가 정상입니다.", time)
                RunOutcome.NO_NEW_BLOCK -> RecentRow(Light.BLUE, "$name 새 블록 대기", ReasonText.of(reason), time)
                RunOutcome.MISMATCH -> RecentRow(Light.RED, "$name 값 불일치", ReasonText.of(reason), time)
                RunOutcome.STOPPED -> RecentRow(Light.GRAY, "$name 확인 멈춤", ReasonText.of(reason), time)
                RunOutcome.FAILED -> RecentRow(Light.GRAY, "$name 다시 확인 예정", ReasonText.of(reason), time)
            }
        }
        private fun stamp(pattern: String, millis: Long) = SimpleDateFormat(pattern, Locale.KOREA).format(Date(millis))
    }
}
