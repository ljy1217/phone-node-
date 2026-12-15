package bitcoin

import core.FinalizedPoint
import core.JvmEd25519Verifier
import core.TrustSnapshot
import core.VerificationEngine

/** Live check: LiveCheck <source1> <source2> <checkpointHeight> <checkpointHash>. Prints status only. */
fun main(args: Array<String>) {
    require(args.size == 4) { "usage: LiveCheck src1 src2 height hash" }
    val cfg = BitcoinLiveConfig(listOf(args[0], args[1]), args[2].toLong(), args[3], 6, 2016, 2_000_000L, 15L)
    val adapter = BitcoinLiveAdapter(cfg)
    val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(cfg.checkpointHeight, cfg.checkpointHash), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
    val r = VerificationEngine(JvmEd25519Verifier(), maxBytes = 2_000_000L, evidenceVerifiers = listOf(BitcoinWorkHeadersEvidenceVerifier())).verify(adapter, trust)
    println("LIVE STATUS ${r.status} height=${r.record?.slot} hash=${r.record?.blockHash} requests=${adapter.requestUsage()} bytes=${adapter.dataUsage().bytes}")
    if (adapter.shouldContinueNextRun) println("다음 실행에서 이어서: checkpointCandidate=${adapter.nextCheckpointCandidate?.height}:${adapter.nextCheckpointCandidate?.blockHash}")
    println("REASONS ${r.reasons.take(6)}")
}
