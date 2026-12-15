package bitcoin

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Real mainnet headers replayed through batch responses, including nested "extras" data. */
class BitcoinBatchTest {
    private val base = BitcoinLiveAdapterTest.BASE
    private val baseHash = BitcoinLiveAdapterTest.BASE_HASH
    private val sources = listOf("https://one.example/api", "https://two.example/api")
    private val parsed by lazy { BitcoinLiveAdapterTest.REAL_HEADERS.map(BitcoinHeader::fromBytes) }

    private inner class Server(val tip: Int, val extras: Boolean = false) : HttpGetTransport {
        val paths = ArrayList<String>()
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
            val path = url.substringAfter("/api"); paths += path
            val body = when {
                path == "/blocks/tip/height" -> (base + tip).toString()
                path.startsWith("/blocks/") -> {
                    val top = minOf(path.substringAfterLast('/').toLong() - base, tip.toLong()).toInt()
                    (top downTo maxOf(top - 9, 0)).joinToString(",", "[", "]") { i -> block(i) }
                }
                path.startsWith("/block-height/") -> parsed[(path.substringAfterLast('/').toLong() - base).toInt()].hash
                else -> parsed.first { path.contains(it.hash) }.raw.joinToString("") { "%02x".format(it.toInt() and 255) }
            }
            return RpcResponse(200, body.toByteArray())
        }
        private fun block(i: Int): String {
            val h = parsed[i]
            val more = if (extras) ",\"extras\":{\"id\":\"bad\",\"height\":1,\"pool\":{\"name\":\"a}]\\\"b\",\"nonce\":7},\"feeRange\":[1,2.5,null,true]}" else ""
            return "{\"id\":\"${h.hash}\",\"height\":${base + i},\"version\":${h.version.toInt()},\"timestamp\":${h.timestamp},\"bits\":${h.bits}," +
                "\"nonce\":${h.nonce},\"merkle_root\":\"${h.merkleRoot}\",\"previousblockhash\":\"${h.previousHash}\"$more}"
        }
    }

    private fun run(server: Server): Pair<VerificationResult, BitcoinLiveAdapter> {
        val adapter = BitcoinLiveAdapter(BitcoinLiveConfig(sources, base, baseHash), server)
        val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(base, baseHash), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        return VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(BitcoinWorkHeadersEvidenceVerifier())).verify(adapter, trust) to adapter
    }

    @Test fun nestedExtrasAreSkippedWithoutFallingBackToSingleRequests() {
        val server = Server(40, extras = true)
        val (result, _) = run(server)
        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(1, server.paths.count { it.endsWith("/header") })
    }

    @Test fun fullRunAcrossDifficultyChangeStaysWithinRequestAndByteLimits() {
        val server = Server(2021)
        val (result, adapter) = run(server)
        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(base + 2016, result.record!!.slot)
        assertTrue(adapter.requestUsage() <= 240, "requests=${adapter.requestUsage()}")
        assertTrue(adapter.dataUsage().bytes < 1_200_000, "bytes=${adapter.dataUsage().bytes}")
    }

    @Test fun spareSourceIsAskedOnlyWhenAnotherDoesNotAnswer() {
        val three = sources + "https://three.example/api"
        fun check(down: String?): Pair<ResultStatus, Set<String>> {
            val server = Server(40); val asked = LinkedHashSet<String>()
            val http = HttpGetTransport { url, timeout, max ->
                val host = url.substringAfter("https://").substringBefore('.'); asked += host
                if (host == down) RpcResponse(503, ByteArray(0)) else server.get(url, timeout, max)
            }
            val adapter = BitcoinLiveAdapter(BitcoinLiveConfig(three, base, baseHash), http)
            val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(base, baseHash), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
            return VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(BitcoinWorkHeadersEvidenceVerifier())).verify(adapter, trust).status to asked
        }
        assertEquals(ResultStatus.VERIFIED to setOf("one", "two"), check(null))
        assertEquals(ResultStatus.VERIFIED to setOf("one", "two", "three"), check("one"))
        assertEquals(ResultStatus.VERIFIED to setOf("one", "two", "three"), check("two"))
    }

    @Test fun constructorsUsedByTheAndroidBridgeStayAvailable() {
        assertNotNull(BitcoinLiveConfig::class.java.getConstructor(List::class.java, java.lang.Long.TYPE, String::class.java,
            Integer.TYPE, Integer.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE))
        assertNotNull(BitcoinLiveAdapter::class.java.getConstructor(BitcoinLiveConfig::class.java, HttpGetTransport::class.java))
    }

    @Test fun malformedJsonIsRejected() {
        listOf("", "[", "[{]", "[{\"a\":1}", "[{\"a\":1}]x", "{}", "[{\"a\":1,\"a\":2}]", "[" + "[".repeat(50)).forEach { text ->
            assertThrows(IllegalArgumentException::class.java) { FlatJsonObjects.parse(text) }
        }
        assertEquals(listOf(mapOf("a" to "x", "b" to "-3")), FlatJsonObjects.parse(" [ {\"a\" : \"x\", \"c\":{\"b\":9}, \"b\":-3 } ] "))
    }
}
