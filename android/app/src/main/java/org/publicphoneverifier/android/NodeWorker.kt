package org.publicphoneverifier.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import core.VerificationEngine
import solana.SolanaCompatibleAdapter
import java.time.LocalDate
import java.util.concurrent.FutureTask
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class NodeWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    @Volatile private var activeTask: FutureTask<*>? = null

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // When WorkManager stops this worker the coroutine is cancelled; also cancel the blocking task.
        coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { activeTask?.cancel(true) }
        val prefs = applicationContext.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
        try {
            val ready = NodeConfig.load(applicationContext)
            val signer = DeviceSigner()
            val keyInfo = signer.keyInfo()
            val initialBattery = batteryState()
            if (RunPolicy.mustStop(initialBattery.temperatureTenthsC, initialBattery.charging)) {
                return@withContext result(prefs, "중단", if (!initialBattery.charging) "CHARGER_REMOVED" else "TEMPERATURE_AT_OR_ABOVE_40C", keyInfo.hardware)
            }
            val pool = Executors.newSingleThreadExecutor()
            val task = FutureTask {
                val adapter = SolanaCompatibleAdapter(ready.adapter, sigVerifier = AndroidEd25519Verifier())
                val result = VerificationEngine(AndroidEd25519Verifier()).verify(adapter, ready.trust)
                result to adapter.dataUsage()
            }
            activeTask = task
            pool.execute(task)
            val started = SystemClock.elapsedRealtime()
            var failure: String? = null
            while (!task.isDone) {
                if (RunPolicy.timeLimitReached(started, SystemClock.elapsedRealtime())) { failure = "RUN_LIMIT_5_MINUTES"; task.cancel(true); break }
                val battery = batteryState()
                if (RunPolicy.mustStop(battery.temperatureTenthsC, battery.charging)) {
                    failure = if (!battery.charging) "CHARGER_REMOVED" else "TEMPERATURE_AT_OR_ABOVE_40C"
                    task.cancel(true); break
                }
                if (isStopped) { failure = "WORK_CANCELLED"; task.cancel(true); break }
                kotlinx.coroutines.delay(RunPolicy.POLL_MS)
            }
            activeTask = null
            pool.shutdownNow()
            val today = LocalDate.now().toString()
            val count = if (prefs.getString("countDay", null) == today) prefs.getInt("count", 0) + 1 else 1
            prefs.edit().putString("countDay", today).putInt("count", count).apply()
            if (failure != null) return@withContext result(prefs, "중단", failure, keyInfo.hardware)
            val (verification, _) = task.get()
            val rec = verification.record
            val saved = if (verification.status == core.ResultStatus.VERIFIED && rec != null) {
                val signature = signer.signRecord(rec)
                RecordStore(applicationContext).save(rec, signature, keyInfo.hardware, System.currentTimeMillis())
                "확인 완료"
            } else "검증 미완료"
            result(prefs, saved, verification.reasons.joinToString(", ").ifBlank { verification.status.name }, keyInfo.hardware)
        } catch (t: Throwable) {
            result(prefs, "오류", "${t.javaClass.simpleName}:${t.message ?: "unknown"}", "확인 불가")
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

    private fun result(prefs: android.content.SharedPreferences, status: String, reason: String, key: String): Result {
        prefs.edit().putLong("lastAt", System.currentTimeMillis()).putString("status", status)
            .putString("reason", reason).putString("keyKind", key).apply()
        return Result.success()
    }
}
