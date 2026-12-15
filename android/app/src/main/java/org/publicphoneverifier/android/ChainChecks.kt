package org.publicphoneverifier.android

import android.content.Context
import android.util.AtomicFile
import core.AttestationRecord
import core.ResultStatus
import core.TrustSnapshot
import core.VerificationEngine
import core.VerificationResult
import ethereum.BeaconHttpTransport
import ethereum.BeaconRequestControl
import ethereum.EthereumCheckpoint
import ethereum.EthereumLightState
import ethereum.EthereumLive
import ethereum.EthereumLiveAdapter
import ethereum.EthereumLiveConfig
import solana.alpenglow.RankMap
import solana.alpenglow.RankMapCache
import solana.alpenglow.RankMember
import solana.alpenglow.RpcJsonTransport
import solana.alpenglow.SolanaLive
import java.io.File

/** Result of one chain check. afterSaved moves the trusted point and runs only after the signed record is stored. */
internal class ChainOutcome(val result: VerificationResult, val afterSaved: (AttestationRecord) -> Unit)

/** Runs one chain against its public sources. Every request goes through the byte and request counters. */
internal class ChainChecks(private val context: Context, private val metrics: HttpMeasurement) {
    private val signatures = AndroidEd25519Verifier()
    @Volatile private var ethereumControl: BeaconRequestControl? = null

    fun run(chain: ChainChoice): ChainOutcome = when (chain) {
        ChainChoice.BITCOIN -> bitcoin()
        ChainChoice.ETHEREUM -> ethereum()
        ChainChoice.SOLANA -> solana()
    }

    fun cancel() { ethereumControl?.cancel() }

    private fun bitcoin(): ChainOutcome {
        val settings = NodePreferences.bitcoin(context)
        val span = NodePreferences.bitcoinSpan(context)
        val config = bitcoin.BitcoinLiveConfig(withSpare(settings.sources), settings.checkpoint.height, settings.checkpoint.hash, 6, span, 2_000_000L, 10L)
        val adapter = bitcoin.BitcoinLiveAdapter(config, { url, timeout, max ->
            metrics.requestStarted()
            bitcoin.UrlGetTransport.get(url, timeout, max).also { metrics.responseReceived(it.body.size) }
        })
        val trust = TrustSnapshot(0, emptyList(), core.FinalizedPoint(settings.checkpoint.height, settings.checkpoint.hash), bitcoin.BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val result = VerificationEngine(signatures, 2_000_000L, listOf(bitcoin.BitcoinWorkHeadersEvidenceVerifier())).verify(adapter, trust)
        if (result.reasons.any { it.contains("LIMIT") }) NodePreferences.setBitcoinSpan(context, span / 2)
        else if (result.status == ResultStatus.VERIFIED && span < 2016) NodePreferences.setBitcoinSpan(context, span * 2)
        return ChainOutcome(result) { CheckpointStore(context).advanceAfterVerified(it) }
    }

    private fun withSpare(sources: List<String>): List<String> {
        fun host(url: String) = java.net.URI(url).host.lowercase()
        return if (sources.any { host(it) == host(BitcoinDefaults.SPARE) }) sources else sources + BitcoinDefaults.SPARE
    }

    private fun ethereum(): ChainOutcome {
        val store = EthereumStateStore(context)
        val control = BeaconRequestControl(120_000).also { ethereumControl = it }
        val http = ethereum.HttpUrlConnectionBeaconTransport()
        val config = EthereumLiveConfig()
        val state = store.load()
        val transport = BeaconHttpTransport { url, c, max ->
            metrics.requestStarted()
            http.get(url, c, max).also { metrics.responseReceived(it.bytesReceived) }
        }
        val checked = EthereumLive.check(config, state, signatures, EthereumLiveAdapter(config, state, transport, control = control))
        return ChainOutcome(checked.result) { checked.nextState?.let(store::save) }
    }

    private fun solana(): ChainOutcome {
        val http = solana.alpenglow.UrlGetTransport()
        val metered = object : RpcJsonTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = count { http.get(url, timeoutSeconds, maxBytes) }
            override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long) = count { http.post(url, jsonBody, timeoutSeconds, maxBytes) }
            private fun count(call: () -> solana.alpenglow.RpcResponse): solana.alpenglow.RpcResponse {
                metrics.requestStarted(); return call().also { metrics.responseReceived(it.body.size) }
            }
        }
        val last = RecordStore(context, ChainChoice.SOLANA).read()?.slot ?: 0L
        return ChainOutcome(SolanaLive.check(metered, SolanaRankMapStore(context), last, signatures).result) { }
    }
}

private fun AtomicFile.replace(text: String) {
    val out = startWrite()
    try { out.write(text.toByteArray(Charsets.UTF_8)); out.fd.sync(); finishWrite(out) } catch (t: Throwable) { failWrite(out); throw t }
}
private fun AtomicFile.text(): String? = if (baseFile.exists()) openRead().use { it.readBytes().toString(Charsets.UTF_8) } else null

/** Ethereum's proven position. Starts from the pinned checkpoint and only moves forward. */
internal class EthereumStateStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "ethereum-light-state-v1.txt"))

    /** A damaged file falls back to the pinned checkpoint; the signed record store still blocks any rollback. */
    fun load(): EthereumLightState = runCatching { file.text()?.let(EthereumLightState::decode) }.getOrNull() ?: EthereumCheckpoint.initialState()

    fun save(next: EthereumLightState) {
        require(next.finalizedSlot > load().finalizedSlot) { "CHECKPOINT_ROLLBACK" }
        file.replace(next.encode())
    }
}

/** One cross-checked Solana validator list, reused until the epoch changes. */
internal class SolanaRankMapStore(context: Context) : RankMapCache {
    private val file = AtomicFile(File(context.filesDir, "solana-rank-map-v1.txt"))

    override fun load(epoch: Long): RankMap? = runCatching {
        val lines = file.text()!!.split('\n')
        require(lines[0] == core.sha256(lines.drop(1).joinToString("\n")))
        val (savedEpoch, total) = lines[1].split(' ').map(String::toLong)
        if (savedEpoch != epoch) return null
        RankMap(epoch, total, lines.drop(2).mapIndexed { rank, line ->
            val f = line.split(' ')
            RankMember(rank, f[0], f[1], core.decodeHex(f[2]), f[3].toLong())
        })
    }.getOrNull()

    override fun save(map: RankMap) {
        val body = "${map.epoch} ${map.totalStake}\n" + map.members.sortedBy { it.rank }.joinToString("\n") { m ->
            "${m.votePubkey} ${m.nodePubkey} ${core.encodeHex(m.blsPublicKey)} ${m.stake}"
        }
        file.replace(core.sha256(body) + "\n" + body)
    }
}
