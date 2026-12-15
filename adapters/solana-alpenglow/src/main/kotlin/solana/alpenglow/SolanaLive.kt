package solana.alpenglow

import core.*

/** Ready-made mainnet setup. The validator list is accepted only when all three operators agree on it. */
object SolanaLive {
    private const val FEED = "https://pipe.network/solana-data/alpenglow"
    val CONFIG = SolanaAlpenglowConfig(
        certificateSources = listOf(FEED),
        rankMapSources = listOf(FEED, "https://api.mainnet-beta.solana.com", "https://solana-rpc.publicnode.com"),
        dataLimitBytes = 1_000_000
    )

    data class Outcome(val result: VerificationResult, val bytes: Long)

    /** lastHeight is the newest slot already verified on this phone; older answers are refused. */
    fun check(http: HttpGetTransport, cache: RankMapCache?, lastHeight: Long, signatures: SignatureVerifier,
              pause: (Long) -> Unit = { Thread.sleep(it) }, part: PartInfo? = null): Outcome {
        val first = once(http, cache, lastHeight, signatures, part)
        // The newest block is sometimes listed a moment before its certificate is published.
        if (first.result.reasons.none { it.contains("PIPE_FINALIZATION_MISSING") || it.contains("PIPE_BLOCK_MISSING") }) return first
        pause(2_000)
        return once(http, cache, lastHeight, signatures, part).let { it.copy(bytes = it.bytes + first.bytes) }
    }

    private fun once(http: HttpGetTransport, cache: RankMapCache?, lastHeight: Long, signatures: SignatureVerifier, part: PartInfo?): Outcome {
        val adapter = SolanaAlpenglowAdapter(CONFIG, http, listOf(PipeCertificateProvider(includeSignerList = false)), rankMapCache = cache)
        val result = try {
            val trust = adapter.refreshTrust(TrustSnapshot(0, emptyList(), chainIdentifier = SolanaAlpenglowAdapter.SOLANA_CHAIN_ID))
            val checked = VerificationEngine(signatures, maxBytes = CONFIG.dataLimitBytes, evidenceVerifiers = listOf(adapter.evidenceVerifier), part = part).verify(adapter, trust)
            val slot = checked.record?.slot
            if (slot != null && slot <= lastHeight)
                VerificationResult(if (slot == lastHeight) ResultStatus.UNVERIFIED else ResultStatus.MISMATCH,
                    listOf(if (slot == lastHeight) NO_NEW else "CHECKPOINT_ROLLBACK"), null)
            else checked
        } catch (e: EvidenceMismatchException) { VerificationResult(ResultStatus.MISMATCH, listOf(e.reason), null) }
        catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            VerificationResult(if (reason.contains("MISMATCH")) ResultStatus.MISMATCH else ResultStatus.UNVERIFIED, listOf(reason), null)
        }
        return Outcome(result, adapter.dataUsage().bytes)
    }
    const val NO_NEW = "NO_NEW_FINALIZED_BLOCK"
}
