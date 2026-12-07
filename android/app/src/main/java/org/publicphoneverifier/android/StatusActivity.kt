package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One native settings/status screen; it exposes no signing control or WebView. */
class StatusActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var chainInfo: TextView
    private lateinit var bitcoinPanel: LinearLayout
    private lateinit var solanaPanel: LinearLayout
    private lateinit var source1: EditText
    private lateinit var source2: EditText
    private lateinit var checkpointHeight: EditText
    private lateinit var checkpointHash: EditText
    private lateinit var solanaRpc1: EditText
    private lateinit var solanaRpc2: EditText
    private val fileRequest = 442

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 20, 24, 20) }
        val scroll = ScrollView(this).apply { addView(content) }
        content.addView(TextView(this).apply { text = "공용 휴대폰 검증 노드"; textSize = 24f })
        chainInfo = TextView(this).apply { textSize = 14f }
        content.addView(chainInfo, lp())
        val choices = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val bitcoinRadio = RadioButton(this).apply { id = View.generateViewId(); text = "비트코인 (기본)" }
        val solanaRadio = RadioButton(this).apply { id = View.generateViewId(); text = "솔라나 호환" }
        choices.addView(bitcoinRadio); choices.addView(solanaRadio); content.addView(choices, lp())

        status = TextView(this).apply { textSize = 16f }
        content.addView(status, lp())

        bitcoinPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        source1 = EditText(this).apply { hint = "공개 HTTPS 헤더 출처 1"; inputType = 33 }
        source2 = EditText(this).apply { hint = "공개 HTTPS 헤더 출처 2"; inputType = 33 }
        checkpointHeight = EditText(this).apply { hint = "신뢰 체크포인트 높이"; inputType = 2 }
        checkpointHash = EditText(this).apply { hint = "신뢰 체크포인트 블록 해시"; inputType = 33 }
        bitcoinPanel.addView(source1, lp()); bitcoinPanel.addView(source2, lp())
        bitcoinPanel.addView(checkpointHeight, lp()); bitcoinPanel.addView(checkpointHash, lp())
        bitcoinPanel.addView(Button(this).apply { text = "기본값 채우기"; setOnClickListener { fillBitcoinDefaults() } }, lp())
        bitcoinPanel.addView(Button(this).apply { text = "비트코인 설정 저장"; setOnClickListener { saveBitcoinSettings() } }, lp())
        content.addView(bitcoinPanel, lp())

        solanaPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        solanaPanel.addView(TextView(this).apply {
            text = "현재 Alpenglow 체인은 확인 불가\n솔라나 호환 화면과 RPC 설정은 유지되며, 확인·서명 작업은 실행하지 않습니다."
            textSize = 15f
        }, lp())
        solanaRpc1 = EditText(this).apply { hint = "공개 RPC 주소 1 (HTTPS)"; inputType = 33 }
        solanaRpc2 = EditText(this).apply { hint = "공개 RPC 주소 2 (HTTPS)"; inputType = 33 }
        solanaPanel.addView(solanaRpc1, lp()); solanaPanel.addView(solanaRpc2, lp())
        solanaPanel.addView(Button(this).apply { text = "솔라나 RPC 주소 저장"; setOnClickListener {
            runCatching { NodeConfig.saveRpc(this@StatusActivity, solanaRpc1.text.toString(), solanaRpc2.text.toString()); toast("주소 저장됨") }
                .onFailure { toast(it.message ?: "저장 실패") }
        } }, lp())
        solanaPanel.addView(Button(this).apply { text = "신뢰 스냅샷 선택"; setOnClickListener { chooseSnapshot() } }, lp())
        content.addView(solanaPanel, lp())

        content.addView(Button(this).apply { text = "지금 확인"; setOnClickListener { requestImmediateCheck() } }, lp())
        content.addView(Button(this).apply { text = "정기 확인 예약"; setOnClickListener {
            PeriodicNodeWork.schedule(this@StatusActivity); toast("충전·비종량 네트워크 조건에서 15분 간격으로 예약했습니다")
        } }, lp())

        val saved = getSharedPreferences("node_config_v1", MODE_PRIVATE)
        solanaRpc1.setText(saved.getString("rpc1", "")); solanaRpc2.setText(saved.getString("rpc2", ""))
        val settings = NodePreferences.bitcoin(this)
        source1.setText(settings.sources[0]); source2.setText(settings.sources[1])
        checkpointHeight.setText(settings.checkpoint.height.toString()); checkpointHash.setText(settings.checkpoint.hash)
        val choice = NodePreferences.chain(this)
        bitcoinRadio.isChecked = choice == ChainChoice.BITCOIN
        solanaRadio.isChecked = choice == ChainChoice.SOLANA_COMPAT
        choices.setOnCheckedChangeListener { _, checkedId ->
            val selected = if (checkedId == solanaRadio.id) ChainChoice.SOLANA_COMPAT else ChainChoice.BITCOIN
            NodePreferences.saveChain(this, selected); updateChainPanel(selected); refresh()
        }
        setContentView(scroll)
        WindowInsetPolicy.install(scroll)
        updateChainPanel(choice)
        refresh()
    }

    override fun onResume() { super.onResume(); if (::status.isInitialized) refresh() }

    private fun fillBitcoinDefaults() {
        source1.setText(BitcoinDefaults.SOURCE_ONE); source2.setText(BitcoinDefaults.SOURCE_TWO)
        val anchor = CheckpointStore(this).getOrCreateDefault()
        checkpointHeight.setText(anchor.height.toString()); checkpointHash.setText(anchor.hash)
    }

    private fun saveBitcoinSettings() = runCatching {
        NodePreferences.saveBitcoin(this, source1.text.toString(), source2.text.toString(), checkpointHeight.text.toString(), checkpointHash.text.toString())
        toast("비트코인 설정을 저장했습니다")
        refresh()
    }.onFailure { toast(it.message ?: "설정 저장 실패") }

    private fun requestImmediateCheck() {
        if (NodePreferences.chain(this) == ChainChoice.SOLANA_COMPAT) {
            showPending("현재 Alpenglow 체인은 확인 불가")
            return
        }
        runCatching {
            NodePreferences.saveBitcoin(this, source1.text.toString(), source2.text.toString(), checkpointHeight.text.toString(), checkpointHash.text.toString())
            ManualCheckGate.request(RunReadiness.current(this)) { NowNodeWork.schedule(this) }
        }.onSuccess { message -> if (message == ManualCheckGate.WAIT_MESSAGE) showPending(message) else toast(message) }
            .onFailure { toast(it.message ?: "작업 예약 실패") }
        refresh()
    }

    private fun showPending(reason: String) {
        getSharedPreferences("node_status_v1", MODE_PRIVATE).edit().putLong("lastAt", System.currentTimeMillis())
            .putString("chain", NodePreferences.chain(this).label).putString("status", "대기")
            .putString("reason", reason).apply()
        refresh()
    }

    private fun chooseSnapshot() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE), fileRequest)
    }

    @Deprecated("Use Activity Result API in a later UI-only change")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileRequest && resultCode == RESULT_OK) runCatching {
            val uri = data?.data ?: error("SNAPSHOT_FILE_MISSING")
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readNBytes(1_048_577) }
            AlertDialog.Builder(this).setTitle("신뢰 스냅샷 확인")
                .setMessage("신뢰 대상과 지분 기준을 직접 검토했습니까?")
                .setNegativeButton("취소", null)
                .setPositiveButton("확인했음") { _, _ -> runCatching { NodeConfig.saveSnapshot(this, bytes, humanConfirmed = true) }
                    .onSuccess { toast("스냅샷 저장됨") }.onFailure { toast(it.message ?: "스냅샷 오류") } }
                .show()
        }.onFailure { toast(it.message ?: "스냅샷 오류") }
    }

    private fun updateChainPanel(choice: ChainChoice) {
        bitcoinPanel.visibility = if (choice == ChainChoice.BITCOIN) View.VISIBLE else View.GONE
        solanaPanel.visibility = if (choice == ChainChoice.SOLANA_COMPAT) View.VISIBLE else View.GONE
        chainInfo.text = "선택 체인: ${choice.label}"
    }

    private fun refresh() {
        val p = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val time = p.getLong("lastAt", 0L).takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(it)) } ?: "기록 없음"
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val count = if (p.getString("countDay", null) == today) p.getInt("count", 0) else 0
        val checkpoint = runCatching { CheckpointStore(this).getOrCreateDefault() }.getOrNull()
        val confirmedHeight = p.getLong("lastConfirmedHeight", -1L).takeIf { it >= 0 }?.toString() ?: "실제 확인 기록 없음"
        val confirmedHash = p.getString("lastConfirmedHash", "기록 없음")
        status.text = "체인 이름: ${NodePreferences.chain(this).label}\n마지막 확정 높이: $confirmedHeight\n마지막 확정 해시: $confirmedHash\n신뢰 체크포인트: ${checkpoint?.height ?: "없음"}\n마지막 실행: $time\n결과: ${p.getString("status", "대기")}\n이유: ${p.getString("reason", "확인 예약 전")}\n열쇠 종류: ${p.getString("keyKind", "미생성")}\n오늘 작업 횟수: $count"
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 }
}
