package ethereum

import core.JvmEd25519Verifier

/** Live check against the two default public sources, starting from the pinned checkpoint. */
fun main() {
    val started = System.nanoTime()
    val r = EthereumLive.check(EthereumLiveConfig(), EthereumCheckpoint.initialState(), JvmEd25519Verifier())
    println("LIVE STATUS ${r.result.status} slot=${r.result.record?.slot} root=${r.result.record?.blockHash} bytes=${r.bytes} " +
        "ms=${(System.nanoTime() - started) / 1_000_000} reasons=${r.result.reasons}")
    if (r.result.record == null) kotlin.system.exitProcess(1)
}
