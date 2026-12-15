package bitcoin

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import testkit.PartContract
import testkit.PartFixture

class BitcoinPartTest {
    private val base = BitcoinLiveAdapterTest.BASE
    private val parsed by lazy { BitcoinLiveAdapterTest.REAL_HEADERS.map(BitcoinHeader::fromBytes) }
    private val start = FinalizedPoint(base, BitcoinLiveAdapterTest.BASE_HASH)
    private fun part() = BitcoinPart(listOf("https://one.example.com/api", "https://two.example.com/api"), start)
    private fun reply(url: String, tip: Int): ByteArray? {
        val path = url.substringAfter("/api")
        return when {
            path == "/blocks/tip/height" -> (base + tip).toString()
            path.startsWith("/blocks/") -> minOf(path.substringAfterLast('/').toLong() - base, tip.toLong()).toInt().let { top ->
                (top downTo maxOf(top - 9, 0)).joinToString(",", "[", "]") { i -> parsed[i].let { h ->
                    "{\"id\":\"${h.hash}\",\"height\":${base + i},\"version\":${h.version},\"timestamp\":${h.timestamp},\"bits\":${h.bits},\"nonce\":${h.nonce}," +
                        "\"merkle_root\":\"${h.merkleRoot}\",\"previousblockhash\":\"${h.previousHash}\"}" } } }
            path.startsWith("/block-height/") -> parsed.getOrNull((path.substringAfterLast('/').toLong() - base).toInt())?.hash
            else -> parsed.firstOrNull { path.contains(it.hash) }?.let { encodeHex(it.raw) }
        }?.toByteArray()
    }

    @Test fun passesTheCommonPartExam() = PartContract.check(
        PartFixture({ part() }, { url, _ -> reply(url, 20) }, FinalizedPoint(base + 15, parsed[15].hash), 0, mutations = 400))

    @Test fun savedHeaderCutsRequestsAndCannotBeForged() {
        val storage = MemoryStorage(); var requests = 0; var tip = 20
        val raw = object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) = HttpReply(200, reply(url, tip)!!) }
        fun host() = PartHost(raw, { storage }, JvmEd25519Verifier(), onRequest = { requests++ }, pause = {})
        val first = host().run(part(), null); host().commit(part(), first)
        tip = 21; requests = 0
        val last = first.result.record!!.let { FinalizedPoint(it.slot, it.blockHash) }
        assertEquals(base + 16, host().run(part(), last).result.record!!.slot)
        assertEquals(6, requests)
        storage.write("anchor", encodeHex(parsed[3].raw)); requests = 0
        assertEquals(base + 16, host().run(part(), last).result.record!!.slot)
        assertEquals(9, requests)
    }

    @Test fun limitHalvesTheStepAndProgressContinues() {
        val storage = MemoryStorage(); var last: FinalizedPoint? = null
        val raw = object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) =
            if (url.contains("/blocks/") && !url.endsWith("tip/height")) HttpReply(404, ByteArray(0)) else HttpReply(200, reply(url, 900)!!) }
        repeat(12) {
            val host = PartHost(raw, { storage }, JvmEd25519Verifier(), pause = {}); val r = host.run(part(), last)
            r.result.record?.let { last = FinalizedPoint(it.slot, it.blockHash); host.commit(part(), r) }
        }
        assertTrue((last?.height ?: 0) > base + 200, "stuck at ${last?.height}")
    }
}
