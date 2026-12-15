package org.publicphoneverifier.android

import android.content.Context
import core.ResultStatus

/** What one chain check ended as, in the words the screen and the export use. */
internal enum class RunOutcome {
    VERIFIED, NO_NEW_BLOCK, MISMATCH, FAILED, STOPPED;
    companion object {
        fun of(status: ResultStatus, reason: String) = when {
            reason.startsWith("NO_NEW_") -> NO_NEW_BLOCK
            status == ResultStatus.MISMATCH -> MISMATCH
            else -> FAILED
        }
    }
}

/** Small running totals and the latest result per chain. No address, account or location is stored. */
internal class NodeStatusStore(context: Context) {
    private val p = context.getSharedPreferences("node_status_v2", Context.MODE_PRIVATE)

    data class Chain(val lastAt: Long, val outcome: RunOutcome?, val reason: String, val height: Long?, val verifiedAt: Long)
    data class Totals(val firstRunAt: Long, val runMillis: Long, val verified: Long)

    fun chain(c: ChainChoice) = Chain(p.getLong("${c.name}-at", 0), p.getString("${c.name}-outcome", null)?.let { runCatching { RunOutcome.valueOf(it) }.getOrNull() },
        p.getString("${c.name}-reason", "")!!, p.getLong("${c.name}-height", -1).takeIf { it >= 0 }, p.getLong("${c.name}-okAt", 0))
    fun totals() = Totals(p.getLong("firstRunAt", 0), p.getLong("runMillis", 0), p.getLong("verified", 0))
    /** Ignored after the run limit, in case Android ended the app in the middle of a check. */
    fun running(now: Long = System.currentTimeMillis()): ChainChoice? =
        if (now - p.getLong("runningAt", 0) > RunPolicy.MAX_RUN_MS) null
        else p.getString("running", null)?.let { runCatching { ChainChoice.valueOf(it) }.getOrNull() }
    fun setRunning(c: ChainChoice?) { p.edit().putString("running", c?.name).putLong("runningAt", System.currentTimeMillis()).apply() }

    fun finish(c: ChainChoice, outcome: RunOutcome, reason: String, height: Long?, run: ExecutionMeasurement) {
        val e = p.edit().putLong("${c.name}-at", run.endedAtMillis).putString("${c.name}-outcome", outcome.name).putString("${c.name}-reason", reason)
            .putLong("runMillis", p.getLong("runMillis", 0) + run.durationMillis)
        if (p.getLong("firstRunAt", 0) == 0L) e.putLong("firstRunAt", run.startedAtMillis)
        if (height != null) e.putLong("${c.name}-height", height).putLong("verified", p.getLong("verified", 0) + 1)
        if (outcome == RunOutcome.VERIFIED || outcome == RunOutcome.NO_NEW_BLOCK) e.putLong("${c.name}-okAt", run.endedAtMillis)
        e.commit()
    }

    fun keyProofHash(): String = p.getString("keyProofHash", "")!!
    fun keyKind(): String = p.getString("keyKind", "첫 확인 뒤 표시")!!
    fun keyProof(): String = p.getString("keyProof", "첫 확인 뒤 표시")!!
    fun saveKeyProof(hash: String, kind: String, proof: String) = p.edit().putString("keyProofHash", hash).putString("keyKind", kind).putString("keyProof", proof).apply()
}

/** Plain-Korean text for machine reasons. Unknown codes are shown as they are, never hidden. */
internal object ReasonText {
    fun of(reason: String): String = when {
        reason.startsWith("NO_NEW_") -> "새로 확정된 블록을 기다립니다."
        reason == "CHARGER_REMOVED" -> "충전기가 빠져 멈췄습니다."
        reason == "WIFI_DISCONNECTED" || reason == "NETWORK_BECAME_METERED" -> "와이파이가 끊겨 멈췄습니다."
        reason == "TEMPERATURE_AT_OR_ABOVE_40C" -> "휴대폰이 40°C가 넘어 멈췄습니다."
        reason == "BATTERY_LOW" -> "배터리가 부족해 멈췄습니다."
        reason == "RUN_LIMIT_5_MINUTES" -> "5분 제한으로 멈췄습니다."
        reason == "WORK_CANCELLED" -> "안드로이드가 작업을 미뤘습니다."
        reason.contains("PIPE_") -> "갓 나온 블록이라 다음에 다시 봅니다."
        reason.contains("PART_CRASHED") || reason.contains("LIMIT") -> "부품이 제한을 넘어 멈췄습니다."
        reason.contains("MISMATCH") || reason.contains("DISAGREEMENT") || reason.contains("ROLLBACK") -> "출처 값이 서로 달라 거부했습니다."
        reason.contains("NOT_AT_SAME_SLOT") || reason.contains("TIP_SOURCES") -> "출처끼리 아직 맞지 않아 다음에 다시 봅니다."
        reason.contains("HTTP") || reason.contains("CANCELLED") || reason.contains("Unable to resolve") || reason.contains("timeout", true) || reason.contains("connect", true) -> "공개 서버 응답이 없어 다음에 다시 봅니다."
        reason.contains("KEYSTORE") -> "이 휴대폰의 안전한 열쇠를 쓸 수 없습니다."
        else -> "확인하지 못했습니다: ${reason.take(40)}"
    }
}
