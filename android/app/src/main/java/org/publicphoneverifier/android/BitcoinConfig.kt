package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import core.AttestationRecord
import core.ResultStatus
import org.json.JSONObject

internal enum class ChainChoice(val label: String, val title: String, val recordFile: String) {
    SOLANA("솔라나", "SOLANA", "attestation-solana-v1.json"),
    BITCOIN("비트코인", "BITCOIN", "attestation-v1.json"),
    ETHEREUM("이더리움", "ETHEREUM", "attestation-ethereum-v1.json");
    fun next() = entries[(ordinal + 1) % entries.size]
}

internal data class BitcoinSettings(val sources: List<String>, val checkpoint: CheckpointStore.Checkpoint)

internal object BitcoinDefaults {
    const val SOURCE_ONE = "https://blockstream.info/api"
    const val SOURCE_TWO = "https://mempool.space/api"
    const val SPARE = "https://mempool.emzy.de/api"
    const val CHECKPOINT_HEIGHT = 980235L
    const val CHECKPOINT_HASH = "000000000000000000009ddf759708b0f22b5b6619590702f2ef2dc229310920"
    const val CHECKPOINT_SOURCE = "blockstream.info와 mempool.space가 같은 해시를 돌려주고 작업증명 연결까지 확인, 2026-12-15"
}

internal object NodePreferences {
    private const val NAME = "n2_android_chain_v2"

    fun chain(context: Context): ChainChoice = runCatching {
        ChainChoice.valueOf(prefs(context).getString("chain", ChainChoice.SOLANA.name)!!)
    }.getOrDefault(ChainChoice.SOLANA)

    fun saveChain(context: Context, choice: ChainChoice) {
        prefs(context).edit().putString("chain", choice.name).apply()
    }

    fun enabled(context: Context): List<ChainChoice> = ChainChoice.entries.filter { prefs(context).getBoolean("on-${it.name}", true) }
    fun setEnabled(context: Context, chain: ChainChoice, on: Boolean) = prefs(context).edit().putBoolean("on-${chain.name}", on).apply()
    fun auto(context: Context) = prefs(context).getBoolean("auto", true)
    fun setAuto(context: Context, on: Boolean) = prefs(context).edit().putBoolean("auto", on).apply()

    /** Headers asked for per run; halved after hitting a limit so a long gap is still crossed step by step. */
    fun bitcoinSpan(context: Context) = prefs(context).getInt("btcSpan", 2016).coerceIn(16, 2016)
    fun setBitcoinSpan(context: Context, span: Int) = prefs(context).edit().putInt("btcSpan", span.coerceIn(16, 2016)).apply()

    fun bitcoin(context: Context): BitcoinSettings {
        val p = prefs(context)
        val sourceOne = p.getString("source1", BitcoinDefaults.SOURCE_ONE)!!
        val sourceTwo = p.getString("source2", BitcoinDefaults.SOURCE_TWO)!!
        val checkpoint = CheckpointStore(context).getOrCreateDefault()
        return BitcoinSettings(listOf(sourceOne, sourceTwo), checkpoint)
    }

    fun saveBitcoin(context: Context, sourceOne: String, sourceTwo: String, heightText: String, hashText: String) {
        val sources = listOf(sourceOne.trim().trimEnd('/'), sourceTwo.trim().trimEnd('/'))
        require(sources.distinct().size >= 2 && sources.all(::validHttpsSource)) { "TWO_DISTINCT_HTTPS_SOURCES_REQUIRED" }
        val height = heightText.trim().toLongOrNull() ?: error("CHECKPOINT_HEIGHT_INVALID")
        require(height >= 0) { "CHECKPOINT_HEIGHT_INVALID" }
        val hash = hashText.trim().lowercase()
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        CheckpointStore(context).saveUserCheckpoint(height, hash)
        prefs(context).edit().putString("source1", sources[0]).putString("source2", sources[1]).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun validHttpsSource(value: String): Boolean = runCatching {
        val uri = Uri.parse(value)
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null && uri.query == null
    }.getOrDefault(false)
}

/** Monotonic trust anchor and latest accepted checkpoint; no update is made from a placeholder result. */
internal class CheckpointStore(
    context: Context,
    private val lastSignedRecord: () -> RecordStore.Saved? = { RecordStore(context).read() }
) {
    data class Checkpoint(val height: Long, val hash: String)
    private val file = android.util.AtomicFile(java.io.File(context.filesDir, "bitcoin-checkpoint-v1.json"))

    fun getOrCreateDefault(): Checkpoint = synchronized(LOCK) {
        val checkpoint = if (file.baseFile.exists()) readFile() else Checkpoint(BitcoinDefaults.CHECKPOINT_HEIGHT, BitcoinDefaults.CHECKPOINT_HASH).also(::write)
        recoverFromSignedRecord(checkpoint)
    }

    fun read(): Checkpoint = synchronized(LOCK) {
        recoverFromSignedRecord(readFile())
    }

    fun saveUserCheckpoint(height: Long, hash: String) = synchronized(LOCK) {
        val previous = getOrCreateDefault()
        require(height > previous.height || (height == previous.height && hash.equals(previous.hash, true))) {
            if (height == previous.height) "CHECKPOINT_HASH_CONFLICT" else "CHECKPOINT_ROLLBACK"
        }
        write(Checkpoint(height, hash.lowercase()))
    }

    fun advanceAfterVerified(record: AttestationRecord) = synchronized(LOCK) {
        require(record.status == ResultStatus.VERIFIED && record.chainIdentifier == "bitcoin-mainnet") { "BITCOIN_VERIFIED_RECORD_REQUIRED" }
        val previous = getOrCreateDefault()
        val saved = lastSignedRecord()
        if (previous.height == record.slot && previous.hash.equals(record.blockHash, true) &&
            saved?.status == ResultStatus.VERIFIED.name && saved.chainIdentifier == "bitcoin-mainnet" && saved.slot == record.slot &&
            saved.blockHash.equals(record.blockHash, true)) return@synchronized
        require(record.slot > previous.height) { if (record.slot == previous.height) "DUPLICATE_CHECKPOINT" else "CHECKPOINT_ROLLBACK" }
        require(record.blockHash.matches(Regex("[0-9a-fA-F]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        write(Checkpoint(record.slot, record.blockHash.lowercase()))
    }

    private fun write(checkpoint: Checkpoint) = synchronized(LOCK) {
        val stream = file.startWrite()
        try {
            stream.write(JSONObject().put("height", checkpoint.height).put("hash", checkpoint.hash).toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (t: Throwable) { file.failWrite(stream); throw t }
    }

    private fun readFile(): Checkpoint {
        val json = JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        val height = json.getLong("height")
        val hash = json.getString("hash").lowercase()
        require(height >= 0 && hash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_STORE_INVALID" }
        return Checkpoint(height, hash)
    }

    private fun recoverFromSignedRecord(checkpoint: Checkpoint): Checkpoint {
        val signed = lastSignedRecord() ?: return checkpoint
        if (signed.status != ResultStatus.VERIFIED.name || signed.chainIdentifier != "bitcoin-mainnet" || signed.slot <= checkpoint.height) return checkpoint
        require(signed.blockHash.matches(Regex("[0-9a-fA-F]{64}"))) { "SIGNED_CHECKPOINT_HASH_INVALID" }
        return Checkpoint(signed.slot, signed.blockHash.lowercase()).also(::write)
    }

    companion object { private val LOCK = Any() }
}

internal data class WifiReadiness(val charging: Boolean, val wifi: Boolean, val unmetered: Boolean, val batteryNotLow: Boolean) {
    val ready: Boolean get() = charging && wifi && unmetered && batteryNotLow
}

internal object ManualCheckGate {
    const val WAIT_MESSAGE = "충전기와 와이파이를 연결하면 시작합니다"
    fun request(readiness: WifiReadiness, schedule: () -> Unit): String {
        if (!readiness.ready) return WAIT_MESSAGE
        schedule()
        return "확인 작업을 예약했습니다"
    }
}
