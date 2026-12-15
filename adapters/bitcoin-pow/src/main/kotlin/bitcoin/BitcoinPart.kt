package bitcoin

import core.*

/** Bitcoin in the common plug. start is the pinned point; the host's last verified point wins once there is one. */
class BitcoinPart(private val sources: List<String>, private val start: FinalizedPoint) : VerificationPart {
    override val info = PartInfo("bitcoin-pow", "비트코인", PartKind.CHAIN, 2, BitcoinLiveAdapter.MAINNET_CHAIN_ID,
        sources.map { java.net.URI(it).host.lowercase() }.toSet(), 2_000_000, 300, emptyList())

    override fun check(context: PartContext): PartOutcome {
        val trusted = context.lastVerified?.takeIf { it.height > start.height } ?: start
        // Halved after hitting a limit, so a long gap is still crossed step by step.
        val span = (context.storage.read("span")?.toIntOrNull() ?: 2016).coerceIn(16, 2016)
        val anchor = context.storage.read("anchor")?.let { runCatching { decodeHex(it) }.getOrNull() }
        val adapter = BitcoinLiveAdapter(BitcoinLiveConfig(sources, trusted.height, trusted.blockHash, 6, span, info.maxBytes, 10L),
            { url, timeout, max -> context.http.get(url, timeout, max).let { RpcResponse(it.status, it.body) } }, context.pause, anchor)
        val trust = TrustSnapshot(0, emptyList(), trusted, info.domain)
        val result = VerificationEngine(context.signatures, info.maxBytes, listOf(BitcoinWorkHeadersEvidenceVerifier()), info).verify(adapter, trust)
        if (result.reasons.any { it.contains("LIMIT") }) context.storage.write("span", (span / 2).coerceAtLeast(16).toString())
        else if (result.status == ResultStatus.VERIFIED && span < 2016) context.storage.write("span", (span * 2).coerceAtMost(2016).toString())
        return PartOutcome(result, adapter.verifiedHeader?.let { mapOf("anchor" to encodeHex(it)) }.orEmpty())
    }
}
