package org.publicphoneverifier.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import core.ResultStatus
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class NodeWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    @Volatile private var activeTask: FutureTask<*>? = null

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // CoroutineWorker cancels this coroutine on stop; also cancel the blocking task.
        coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { activeTask?.cancel(true) }
        val prefs = applicationContext.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
        val chain = NodePreferences.chain(applicationContext)
        val count = incrementCount(prefs)
        try {
            val readiness = RunReadiness.current(applicationContext)
            if (!readiness.ready) return@withContext result(prefs, chain, "대기", ManualCheckGate.WAIT_MESSAGE, "미확인")
            if (chain == ChainChoice.SOLANA_COMPAT) {
                return@withContext result(prefs, chain, "확인 불가", "현재 Alpenglow 체인은 확인 불가", "미생성")
            }

            val settings = NodePreferences.bitcoin(applicationContext)
            val signer = DeviceSigner()
            val keyInfo = signer.keyInfo()
            val pool = Executors.newSingleThreadExecutor()
            val task = FutureTask { BitcoinAdapterBridge.verify(settings) }
            activeTask = task
            pool.execute(task)
            val started = SystemClock.elapsedRealtime()
            var stopReason: String? = null
            while (!task.isDone) {
                if (RunPolicy.timeLimitReached(started, SystemClock.elapsedRealtime())) {
                    stopReason = "RUN_LIMIT_5_MINUTES"; task.cancel(true); break
                }
                val battery = batteryState()
                if (RunPolicy.mustStop(battery.temperatureTenthsC, battery.charging)) {
                    stopReason = if (!battery.charging) "CHARGER_REMOVED" else "TEMPERATURE_AT_OR_ABOVE_40C"
                    task.cancel(true); break
                }
                val readyNow = RunReadiness.current(applicationContext)
                if (!readyNow.wifi || !readyNow.unmetered || !readyNow.batteryNotLow) {
                    stopReason = when {
                        !readyNow.wifi -> "WIFI_DISCONNECTED"
                        !readyNow.unmetered -> "NETWORK_BECAME_METERED"
                        else -> "BATTERY_LOW"
                    }
                    task.cancel(true); break
                }
                if (isStopped) { stopReason = "WORK_CANCELLED"; task.cancel(true); break }
                kotlinx.coroutines.delay(RunPolicy.POLL_MS)
            }
            activeTask = null
            pool.shutdownNow()
            if (stopReason != null) return@withContext result(prefs, chain, "중단", stopReason, keyInfo.hardware, count)

            val verification = task.get()
            val record = verification.record
            if (verification.status == ResultStatus.VERIFIED && record != null) {
                val signature = signer.signRecord(record)
                RecordStore(applicationContext).save(record, signature, keyInfo.hardware, System.currentTimeMillis())
                CheckpointStore(applicationContext).advanceAfterVerified(record)
                result(prefs, chain, "확인 완료", "비트코인 작업증명 증거와 헤더 체인 확인 완료", keyInfo.hardware, count,
                    CheckpointStore.Checkpoint(record.slot, record.blockHash))
            } else {
                result(prefs, chain, "검증 미완료", verification.reasons.joinToString(", ").ifBlank { verification.status.name }, keyInfo.hardware, count)
            }
        } catch (t: Throwable) {
            val reason = when (t) {
                is ClassNotFoundException -> "BITCOIN_ADAPTER_NOT_MERGED"
                else -> "${t.javaClass.simpleName}:${t.message ?: "unknown"}"
            }
            result(prefs, chain, "오류", reason, "확인 불가")
        }
    }

    private data class BatteryState(val temperatureTenthsC: Int, val charging: Boolean)
    private fun batteryState(): BatteryState {
        val i = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: error("BATTERY_STATE_UNAVAILABLE")
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return BatteryState(i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0), charging)
    }

    private fun incrementCount(prefs: android.content.SharedPreferences): Int {
        val today = LocalDate.now().toString()
        val count = if (prefs.getString("countDay", null) == today) prefs.getInt("count", 0) + 1 else 1
        prefs.edit().putString("countDay", today).putInt("count", count).apply()
        return count
    }

    private fun result(prefs: android.content.SharedPreferences, chain: ChainChoice, status: String, reason: String, key: String,
                       count: Int? = null, confirmed: CheckpointStore.Checkpoint? = null): Result {
        val cp = runCatching { CheckpointStore(applicationContext).getOrCreateDefault() }.getOrNull()
        val editor = prefs.edit().putLong("lastAt", System.currentTimeMillis()).putString("chain", chain.label)
            .putString("status", status).putString("reason", reason).putString("keyKind", key)
        if (count != null) editor.putString("countDay", LocalDate.now().toString()).putInt("count", count)
        if (cp != null) editor.putLong("checkpointHeight", cp.height).putString("checkpointHash", cp.hash)
        if (confirmed != null) editor.putLong("lastConfirmedHeight", confirmed.height).putString("lastConfirmedHash", confirmed.hash)
        editor.apply()
        return Result.success()
    }
}
