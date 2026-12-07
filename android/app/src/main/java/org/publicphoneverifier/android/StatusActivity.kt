package org.publicphoneverifier.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Native read-only status plus explicit setup controls. No WebView or signing action exists here. */
class StatusActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var rpc1: EditText
    private lateinit var rpc2: EditText
    private val fileRequest = 441

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 28, 32, 28) }
        root.addView(TextView(this).apply { text = "휴대폰 검증 노드"; textSize = 24f })
        status = TextView(this).apply { textSize = 16f }
        root.addView(status, lp())
        rpc1 = EditText(this).apply { hint = "공개 RPC 주소 1 (HTTPS)"; inputType = 33 }
        rpc2 = EditText(this).apply { hint = "공개 RPC 주소 2 (HTTPS)"; inputType = 33 }
        val saved = getSharedPreferences("node_config_v1", MODE_PRIVATE)
        rpc1.setText(saved.getString("rpc1", "")); rpc2.setText(saved.getString("rpc2", ""))
        root.addView(rpc1, lp()); root.addView(rpc2, lp())
        root.addView(Button(this).apply { text = "RPC 주소 저장"; setOnClickListener {
            runCatching { NodeConfig.saveRpc(this@StatusActivity, rpc1.text.toString(), rpc2.text.toString()); Toast.makeText(this@StatusActivity,"주소 저장됨",Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this@StatusActivity,it.message ?: "저장 실패",Toast.LENGTH_LONG).show() }
        } }, lp())
        root.addView(Button(this).apply { text = "신뢰 스냅샷 선택"; setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE), fileRequest)
        } }, lp())
        root.addView(Button(this).apply { text = "정기 확인 예약"; setOnClickListener {
            runCatching { NodeConfig.load(this@StatusActivity); PeriodicNodeWork.schedule(this@StatusActivity); Toast.makeText(this@StatusActivity,"충전·비종량 네트워크 조건에서 15분 간격으로 예약됨",Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(this@StatusActivity,it.message ?: "설정 확인 실패",Toast.LENGTH_LONG).show() }
        } }, lp())
        setContentView(root); refresh()
    }

    override fun onResume() { super.onResume(); if (::status.isInitialized) refresh() }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileRequest && resultCode == RESULT_OK) runCatching {
            val uri = data?.data ?: error("SNAPSHOT_FILE_MISSING")
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readNBytes(1_048_577) }
            AlertDialog.Builder(this).setTitle("신뢰 스냅샷 확인")
                .setMessage("스냅샷의 체인 식별자, 신뢰 대상, 지분 및 기준 시점을 직접 확인했습니까? 확인을 누르면 이 파일을 검증 기준으로 저장합니다.")
                .setNegativeButton("취소", null)
                .setPositiveButton("확인했음") { _, _ -> runCatching { NodeConfig.saveSnapshot(this, bytes, humanConfirmed = true) }
                    .onSuccess { Toast.makeText(this,"스냅샷 저장됨",Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(this,it.message ?: "스냅샷 오류",Toast.LENGTH_LONG).show() } }
                .show()
        }.onFailure { Toast.makeText(this,it.message ?: "스냅샷 오류",Toast.LENGTH_LONG).show() }
    }

    private fun refresh() {
        val p = getSharedPreferences("node_status_v1", MODE_PRIVATE)
        val time = p.getLong("lastAt", 0L).takeIf { it > 0 }?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date(it)) } ?: "기록 없음"
        val today = java.text.SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).format(Date())
        val count = if (p.getString("countDay", null) == today) p.getInt("count",0) else 0
        status.text = "마지막 확인: $time\n결과 상태: ${p.getString("status","대기")}\n이유: ${p.getString("reason","설정 후 정기 실행")}\n열쇠 종류: ${p.getString("keyKind","미생성")}\n오늘 작업 횟수: $count"
    }
    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 10 }
}
