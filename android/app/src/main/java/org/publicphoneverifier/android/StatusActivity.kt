package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.WindowCompat
import java.util.concurrent.Executors

/** The only screen. It shows state and sends taps to settings; it has no signing control and no WebView. */
class StatusActivity : Activity() {
    private lateinit var screen: PondView
    private val main = Handler(Looper.getMainLooper())
    private val disk = Executors.newSingleThreadExecutor()
    private val capacity by lazy { PowerEstimate.capacityMah(this) }
    private var nodeNumber: String? = null
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, REFRESH_MILLIS) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply { isAppearanceLightStatusBars = true; isAppearanceLightNavigationBars = true }
        screen = PondView(this).apply { onAction = ::act }
        setContentView(screen)
        WindowInsetPolicy.install(screen)
        if (NodePreferences.auto(this)) PeriodicNodeWork.schedule(this)
    }

    override fun onResume() { super.onResume(); main.removeCallbacks(tick); tick.run() }
    override fun onPause() { main.removeCallbacks(tick); super.onPause() }
    override fun onDestroy() { disk.shutdown(); super.onDestroy() }

    private fun refresh() {
        if (disk.isShutdown) return
        disk.execute {
            val state = runCatching { read() }.getOrNull() ?: return@execute
            main.post { if (!isDestroyed) screen.show(state) }
        }
    }

    private fun read(): HomeState {
        val status = NodeStatusStore(this)
        val store = MeasurementStore(this)
        if (nodeNumber == null) nodeNumber = DeviceSigner(this).nodeNumber()
        return HomeState.from(HomeState.Input(
            now = System.currentTimeMillis(), phone = phoneName(), version = VERSION,
            ready = RunReadiness.current(this), battery = BatteryReading.read(this), auto = NodePreferences.auto(this),
            selected = NodePreferences.chain(this), enabled = NodePreferences.enabled(this), running = status.running(),
            chains = ChainChoice.entries.associateWith(status::chain), totals = status.totals(), today = store.summaryForToday(),
            capacityMah = capacity, recent = store.latestToday(3), nodeNumber = nodeNumber, keyKind = status.keyKind(), keyProof = status.keyProof()
        ))
    }

    /** The name the owner sees in Android settings, e.g. "Galaxy S24 Ultra". Shown here only, never exported. */
    private fun phoneName() = runCatching { Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        ?.trim()?.takeIf { it.isNotEmpty() } ?: Build.MODEL.orEmpty().ifBlank { "안드로이드" }

    private fun act(action: PondAction) {
        when (action) {
            is PondAction.NextChain -> NodePreferences.saveChain(this, NodePreferences.chain(this).next())
            is PondAction.Show -> NodePreferences.saveChain(this, action.chain)
            is PondAction.Toggle -> toggle(action.chain)
            is PondAction.Auto -> {
                val on = !NodePreferences.auto(this)
                NodePreferences.setAuto(this, on)
                if (on) PeriodicNodeWork.schedule(this) else { PeriodicNodeWork.cancel(this); NowNodeWork.cancel(this) }
            }
            is PondAction.CheckNow -> toast(if (NodePreferences.auto(this)) ManualCheckGate.request(RunReadiness.current(this)) { NowNodeWork.schedule(this) } else "자동 검증을 먼저 켜 주세요")
            is PondAction.Export -> export()
            is PondAction.Sample -> trySample()
            is PondAction.BitcoinSources -> editBitcoinSources()
        }
        refresh()
    }

    private fun toggle(chain: ChainChoice) {
        val on = chain !in NodePreferences.enabled(this)
        if (!on && NodePreferences.enabled(this).size == 1) toast("체인은 하나 이상 켜 두어야 합니다") else NodePreferences.setEnabled(this, chain, on)
    }

    /** Runs the bundled sample part and a few forged copies of it right here, without any network. */
    private fun trySample() {
        screen.sample = "확인 중입니다."
        disk.execute {
            val text = runCatching { signedlog.SignedLogSample.run(AndroidEd25519Verifier()) }.fold({ r ->
                if (r.passed) "정상 기록 ${r.verifiedLines}줄 확인, 조작 ${r.attacksRefused}건 모두 거부" else "이상: 정상 ${r.verifiedLines}줄, 조작 ${r.attacksTried}건 중 ${r.attacksRefused}건 거부"
            }, { "실행하지 못했습니다." })
            main.post { if (!isDestroyed) screen.sample = text }
        }
    }

    private fun export() {
        disk.execute {
            val uri = runCatching { MeasurementExporter(applicationContext).createShareUri() }
            main.post {
                if (isDestroyed) return@post
                uri.mapCatching {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, it).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    share.clipData = ClipData.newUri(contentResolver, "폰드 측정 기록", it)
                    startActivity(Intent.createChooser(share, "폰드 측정 기록 내보내기"))
                }.onFailure { toast("내보내지 못했습니다") }
            }
        }
    }

    private fun editBitcoinSources() {
        val now = NodePreferences.bitcoin(this)
        val fields = now.sources.map { EditText(this).apply { setText(it); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; setSingleLine() } }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, p / 2, p, 0); fields.forEach(::addView) }
        fun save(first: String, second: String) = runCatching {
            NodePreferences.saveBitcoin(this, first, second, now.checkpoint.height.toString(), now.checkpoint.hash)
        }.onSuccess { toast("저장했습니다") }.onFailure { toast("서로 다른 https 주소 두 개가 필요합니다") }
        AlertDialog.Builder(this).setTitle("비트코인 출처 두 곳").setView(box)
            .setPositiveButton("저장") { _, _ -> save(fields[0].text.toString(), fields[1].text.toString()) }
            .setNeutralButton("기본값") { _, _ -> save(BitcoinDefaults.SOURCE_ONE, BitcoinDefaults.SOURCE_TWO) }
            .setNegativeButton("취소", null).show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        const val VERSION = "폰드 2"
        private const val REFRESH_MILLIS = 2_000L
    }
}
