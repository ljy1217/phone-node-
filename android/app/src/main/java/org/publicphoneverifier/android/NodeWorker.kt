package org.publicphoneverifier.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Process
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import core.PartOutcome
import core.ResultStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.publicphoneverifier.attestation.AttestationGrade
import org.publicphoneverifier.attestation.KeyAttestationVerifier
import java.util.concurrent.Executors

/** One work cycle: checks every enabled chain in turn, then sleeps until the next cycle. */
internal class NodeWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    private val status = NodeStatusStore(applicationContext)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!RunReadiness.current(applicationContext).ready) return@withContext Result.success()
        val cycleStart = SystemClock.elapsedRealtime()
        val signer = DeviceSigner(applicationContext)
        val key = runCatching { signer.keyInfo() }
        val chainHash = key.getOrNull()?.let { info -> runCatching { recordKeyProof(info) }.getOrNull() }.orEmpty()
        try {
            for (chain in NodePreferences.enabled(applicationContext)) {
                if (!runChain(chain, cycleStart, signer, key, chainHash)) break
            }
        } finally { status.setRunning(null) }
        Result.success()
    }

    /** Returns false when the whole cycle has to stop. */
    private suspend fun runChain(chain: ChainChoice, cycleStart: Long, signer: DeviceSigner, key: kotlin.Result<DeviceSigner.KeyInfo>, chainHash: String): Boolean {
        val startedAt = System.currentTimeMillis()
        val startElapsed = SystemClock.elapsedRealtime()
        val startCpu = Process.getElapsedCpuTime()
        val before = battery()
        val http = HttpMeasurement()
        var outcome = RunOutcome.STOPPED
        var reason = "WORK_CANCELLED"
        var height: Long? = null
        var stopped = false
        status.setRunning(chain)
        val checks = ChainChecks(applicationContext, http)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val info = key.getOrThrow()
            val done = CompletableDeferred<kotlin.Result<PartOutcome>>()
            pool.execute { done.complete(runCatching { checks.run(chain) }) }
            var finished: kotlin.Result<PartOutcome>? = null
            while (finished == null) {
                val stop = stopReason(cycleStart)
                if (stop != null) { reason = stop; stopped = true; break }
                if (SystemClock.elapsedRealtime() - startElapsed >= RunPolicy.CHAIN_LIMIT_MS) { outcome = RunOutcome.FAILED; reason = "CHAIN_TIMEOUT_60_SECONDS"; break }
                finished = withTimeoutOrNull(RunPolicy.POLL_MS) { done.await() }
            }
            if (finished != null) {
                val checked = finished.getOrThrow()
                val record = checked.result.record
                if (checked.result.status == ResultStatus.VERIFIED && record != null) {
                    RecordStore(applicationContext, chain).save(record, signer.signRecord(record), info.hardware, System.currentTimeMillis(), chainHash)
                    checks.commit(chain, checked)
                    if (chain == ChainChoice.BITCOIN) CheckpointStore(applicationContext).advanceAfterVerified(record)
                    outcome = RunOutcome.VERIFIED; reason = "OK"; height = record.slot
                } else {
                    reason = checked.result.reasons.firstOrNull() ?: checked.result.status.name
                    outcome = RunOutcome.of(checked.result.status, reason)
                }
            }
        } catch (c: CancellationException) {
            stopped = true
            throw c
        } catch (t: Throwable) {
            outcome = RunOutcome.FAILED
            reason = t.message ?: t.javaClass.simpleName
        } finally {
            checks.cancel()
            pool.shutdownNow()
            val after = battery()
            val run = ExecutionMeasurement(startedAt, maxOf(startedAt, System.currentTimeMillis()), (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0),
                http.receivedBytes(), http.requests(), before.percent, after.percent, before.temperatureTenthsC, after.temperatureTenthsC,
                before.charging, after.charging, "${outcome.name}:$reason", chain.name, (Process.getElapsedCpuTime() - startCpu).coerceAtLeast(0), height)
            runCatching { MeasurementStore(applicationContext).append(run) }
            status.finish(chain, outcome, reason, height, run)
            android.util.Log.i("POND", "SHOT RUN $chain $outcome $reason height=$height bytes=${run.receivedBytes} cpuMs=${run.cpuMillis} ms=${run.durationMillis}")
        }
        return !stopped
    }

    private fun stopReason(cycleStart: Long): String? {
        if (isStopped) return "WORK_CANCELLED"
        if (RunPolicy.timeLimitReached(cycleStart, SystemClock.elapsedRealtime())) return "RUN_LIMIT_5_MINUTES"
        val battery = battery()
        if (RunPolicy.mustStop(battery.temperatureTenthsC, battery.charging)) return when {
            battery.temperatureTenthsC == null || battery.charging == null -> "BATTERY_STATE_UNAVAILABLE"
            battery.charging != true -> "CHARGER_REMOVED"
            else -> "TEMPERATURE_AT_OR_ABOVE_40C"
        }
        val now = RunReadiness.current(applicationContext)
        return when { !now.wifi -> "WIFI_DISCONNECTED"; !now.unmetered -> "NETWORK_BECAME_METERED"; !now.batteryNotLow -> "BATTERY_LOW"; else -> null }
    }

    /** Stores the certificate chain for export and shows its grade. The grade informs; it never blocks checking. */
    private fun recordKeyProof(info: DeviceSigner.KeyInfo): String {
        val hash = AttestationChainStore(applicationContext).save(info.certificateChain)
        if (status.keyProofHash() != hash) {
            val proof = KeyAttestationVerifier().verify(info.certificateChain, info.challenge, info.appIdentity.packageName,
                info.appIdentity.certificateDigests, info.nodePublicKeySha256, emptySet())
            status.saveKeyProof(hash, info.hardware, when (proof.grade) {
                AttestationGrade.HARDWARE_ATTESTED -> "구글 인증서로 확인됨"
                AttestationGrade.SOFTWARE_ONLY -> "소프트웨어 열쇠"
                AttestationGrade.FAILURE -> "확인 안 됨 (${proof.reason})"
            })
        }
        return hash
    }

    private fun battery() = runCatching { BatteryReading.read(applicationContext) }.getOrDefault(BatteryReading(null, null, null))
}

internal data class BatteryReading(val temperatureTenthsC: Int?, val charging: Boolean?, val percent: Int?) {
    companion object {
        fun read(context: Context): BatteryReading {
            val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return BatteryReading(null, null, null)
            val charging = when (i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            return BatteryReading(i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }, charging,
                if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null)
        }
    }
}
