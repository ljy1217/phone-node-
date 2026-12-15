package solana.alpenglow

import core.JvmEd25519Verifier

/** Runs twice: the first run downloads the validator list, the second shows the everyday cost. */
fun main() {
    val cache = object : RankMapCache {
        private var saved: RankMap? = null
        override fun load(epoch: Long) = saved?.takeIf { it.epoch == epoch }
        override fun save(map: RankMap) { saved = map }
    }
    var last = 0L
    repeat(2) {
        val started = System.nanoTime()
        val r = SolanaLive.check(UrlGetTransport(), cache, last, JvmEd25519Verifier())
        println("LIVE STATUS ${r.result.status} slot=${r.result.record?.slot} block=${r.result.record?.blockHash} bytes=${r.bytes} " +
            "ms=${(System.nanoTime() - started) / 1_000_000} reasons=${r.result.reasons}")
        last = r.result.record?.slot ?: kotlin.system.exitProcess(1)
        Thread.sleep(2_000)
    }
}
