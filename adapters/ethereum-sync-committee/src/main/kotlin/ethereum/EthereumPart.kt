package ethereum

import core.*

/** Ethereum in the common plug. Its proven committees are kept in the part's own storage. */
class EthereumPart(private val config: EthereumLiveConfig = EthereumLiveConfig(),
                   private val start: () -> EthereumLightState = EthereumCheckpoint::initialState) : VerificationPart {
    override val info = PartInfo("ethereum-sync-committee", "이더리움", PartKind.CHAIN, 2, EthereumLiveAdapter.CHAIN_ID,
        config.sources.map { java.net.URI(it.baseUrl).host.lowercase() }.toSet(), config.dataLimitBytes, 60)

    override fun check(context: PartContext): PartOutcome {
        // Damaged storage falls back to the pinned start; the host still refuses anything older than the last record.
        val state = context.storage.read("state")?.let { runCatching { EthereumLightState.decode(it) }.getOrNull() } ?: start()
        val transport = BeaconHttpTransport { url, control, max ->
            control.check()
            val r = context.http.get(url, 10, max.toLong()); BeaconHttpResponse(r.status, r.body)
        }
        val adapter = EthereumLiveAdapter(config, state, transport, context.nowMillis, context.pause, BeaconRequestControl(120_000))
        val checked = EthereumLive.check(config, state, context.signatures, adapter, info)
        return PartOutcome(checked.result, checked.nextState?.let { mapOf("state" to it.encode()) }.orEmpty())
    }
}
