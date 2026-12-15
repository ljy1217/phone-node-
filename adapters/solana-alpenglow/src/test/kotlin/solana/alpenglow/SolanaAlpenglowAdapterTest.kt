package solana.alpenglow

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.math.BigInteger

class SolanaAlpenglowAdapterTest {
    private val certificate = resource("vectors/pipe-mainnet-slot-478807913.json")
    private val rpcRankMap = resource("vectors/official-rankmap-epoch-1108.json")
    private val pipeRankMap = resource("vectors/pipe-voters-epoch-1108.json")
    private val base = "https://pipe.network/solana-data/alpenglow"
    private val blockId = "JC3qWSbzDZkjkrhnY8wKrm62ndh8oz46eQzUFyH24upR"

    @Test fun `supplied actual mainnet certificate verifies through adapter and core engine`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val adapter = adapter(transport)
        val trust = adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        val result = VerificationEngine(SignatureVerifier { _, _, _, _ -> false }, evidenceVerifiers=listOf(adapter.evidenceVerifier))
            .verify(adapter, trust)
        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(478807913L, result.record?.slot)
        assertTrue(result.record!!.voteSignaturesHash.startsWith("trust=multi-source-comparison-only;sha256="))
        assertEquals(646, trust.members.size)
        assertEquals(4, transport.rankMapReads)
    }

    @Test fun `slot block id signature and bitmap mutations never verify`() {
        val mutations = listOf<(String) -> String>(
            { json -> json.replace("\"slot\":478807913", "\"slot\":478807912") },
            { json -> json.replace(blockId, "11111111111111111111111111111111") },
            { json -> json.replace("b3eac662813816a66bc8ea23076b71ee", "03eac662813816a66bc8ea23076b71ee") },
            { json -> json.replaceFirst("008602ff", "008602fe") }
        )
        mutations.forEach { mutate ->
            val changed = mutate(certificate)
            val result = runVerification(FixtureTransport(changed, pipeRankMap, rpcRankMap))
            assertNotEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        }
    }

    @Test fun `rankmap disagreement is rejected`() {
        val altered = rpcRankMap.replace("16271658780451831", "16271658780451832")
        val adapter = adapter(FixtureTransport(certificate, pipeRankMap, altered))
        assertThrows(RuntimeException::class.java) {
            adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }
    }

    @Test fun `bitmap rank count mismatch is rejected`() {
        val changed = certificate.replaceFirst("008602ff", "008702ff")
        val result = runVerification(FixtureTransport(changed, pipeRankMap, rpcRankMap))
        assertNotEquals(ResultStatus.VERIFIED, result.status)
        assertTrue(result.reasons.any { it.contains("RANK_COUNT") || it.contains("MISMATCH") })
    }

    @Test fun `duplicate ranks and duplicate bls keys are not counted twice`() {
        assertEquals(listOf(1, 3), uniqueSignerRanks(listOf(3, 1, 3, 1), 5))
        val members = listOf(
            RankMember(0, "v0", "n0", byteArrayOf(1), 60),
            RankMember(1, "v1", "n1", byteArrayOf(1), 40)
        )
        val keys = members.map { it.blsPublicKey.joinToString("") { b -> "%02x".format(b) } }
        assertEquals(1, keys.distinct().size)
        assertEquals(BigInteger.valueOf(60), acceptedUniqueKeyStake(members))
        assertThrows(IllegalArgumentException::class.java) { uniqueSignerRanks(listOf(5), 5) }
    }

    @Test fun `80 and 60 percent thresholds use exact integer comparison`() {
        assertTrue(stakeMeetsThreshold(BigInteger.valueOf(800), BigInteger.valueOf(1000), 4, 5))
        assertFalse(stakeMeetsThreshold(BigInteger.valueOf(799), BigInteger.valueOf(1000), 4, 5))
        assertTrue(stakeMeetsThreshold(BigInteger.valueOf(600), BigInteger.valueOf(1000), 3, 5))
        assertFalse(stakeMeetsThreshold(BigInteger.valueOf(599), BigInteger.valueOf(1000), 3, 5))
    }

    @Test fun `timeout and oversized responses are rejected`() {
        val timeoutTransport = object : RpcJsonTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = throw SocketTimeoutException("test timeout")
            override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = throw SocketTimeoutException("test timeout")
        }
        val timedAdapter = adapter(timeoutTransport)
        assertThrows(SocketTimeoutException::class.java) {
            timedAdapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }

        val oversized = UrlGetTransport(openConnection={ FakeConnection(it, 200, "12345") }, sleepMillis={})
        assertThrows(HttpBodyTooLargeException::class.java) { oversized.get("https://example.org/x", 1, 4) }
    }


    @Test fun `run data limit is enforced across responses`() {
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val limited = SolanaAlpenglowAdapter(
            SolanaAlpenglowConfig(
                certificateSources=listOf(base),
                rankMapSources=listOf(base, "https://api.mainnet-beta.solana.com"),
                dataLimitBytes=64
            ), transport
        )
        assertThrows(DataLimitExceededException::class.java) {
            limited.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        }
    }

    @Test fun `429 and 503 retries use 1 2 4 seconds and stop after three retries`() {
        val statuses = ArrayDeque(listOf(429, 503, 429, 200))
        val waits = mutableListOf<Long>()
        val transport = UrlGetTransport(openConnection={ url -> FakeConnection(url, statuses.removeFirst(), "ok") }, sleepMillis={ waits += it })
        val response = transport.get("https://example.org/x", 1, 100)
        assertEquals(200, response.status)
        assertArrayEquals("ok".toByteArray(), response.body)
        assertEquals(listOf(1000L, 2000L, 4000L), waits)

        val beforeBusy = waits.size
        val allBusy = UrlGetTransport(openConnection={ url -> FakeConnection(url, 429, "busy") }, sleepMillis={ waits += it })
        assertEquals(429, allBusy.get("https://example.org/x", 1, 100).status)
        assertEquals(beforeBusy + 3, waits.size)
    }

    @Test fun `saved rank map avoids repeat downloads and still rejects changed signatures`() {
        val cache = object : RankMapCache {
            var saved: RankMap? = null
            override fun load(epoch: Long) = saved?.takeIf { it.epoch == epoch }
            override fun save(map: RankMap) { saved = map }
        }
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val signatures = SignatureVerifier { _, _, _, _ -> false }
        val first = SolanaLive.check(transport, cache, 0, signatures)
        assertEquals(ResultStatus.VERIFIED, first.result.status, first.result.reasons.toString())
        assertEquals(3, transport.rankMapReads)
        val second = SolanaLive.check(transport, cache, 478807912, signatures)
        assertEquals(ResultStatus.VERIFIED, second.result.status, second.result.reasons.toString())
        assertEquals(3, transport.rankMapReads)
        assertEquals(listOf(SolanaLive.NO_NEW), SolanaLive.check(transport, cache, 478807913, signatures).result.reasons)
        assertEquals(listOf("CHECKPOINT_ROLLBACK"), SolanaLive.check(transport, cache, 478807914, signatures).result.reasons)
        val changed = FixtureTransport(certificate.replace("b3eac662813816a66bc8ea23076b71ee", "03eac662813816a66bc8ea23076b71ee"), pipeRankMap, rpcRankMap)
        assertNotEquals(ResultStatus.VERIFIED, SolanaLive.check(changed, cache, 0, signatures).result.status)
    }

    @Test fun `real certificate whose last ranked validator did not sign verifies`() {
        val shortCertificate = resource("vectors/pipe-mainnet-slot-481700849.json")
        val voters = resource("vectors/pipe-voters-epoch-1115.json")
        val http = object : RpcJsonTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = RpcResponse(200, when {
                url.endsWith("/index.json") -> """{"cluster":"mainnet-beta","newest_finalized":{"slot":481700849,"block_id":"5bewLSFWTqaYiLjhkFa8LPK6uPkHUXVs4KLUwa4FmZnt"}}"""
                url.contains("/voters/") -> voters
                else -> shortCertificate
            }.toByteArray())
            override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long) =
                RpcResponse(200, resource("vectors/official-rankmap-epoch-1115.json").toByteArray())
        }
        val r = SolanaLive.check(http, null, 0, SignatureVerifier { _, _, _, _ -> false })
        assertEquals(ResultStatus.VERIFIED, r.result.status, r.result.reasons.toString())
    }

    @Test fun `passes the common part exam`() {
        fun reply(url: String, body: String?): ByteArray? = when {
            body != null -> resource("vectors/official-rankmap-epoch-1115.json")
            url.endsWith("/index.json") -> """{"cluster":"mainnet-beta","newest_finalized":{"slot":481700849,"block_id":"5bewLSFWTqaYiLjhkFa8LPK6uPkHUXVs4KLUwa4FmZnt"}}"""
            url.contains("/voters/") -> resource("vectors/pipe-voters-epoch-1115.json")
            url.endsWith("/481700849.json") -> resource("vectors/pipe-mainnet-slot-481700849.json")
            else -> null
        }?.toByteArray()
        val expected = FinalizedPoint(481700849, "5bewLSFWTqaYiLjhkFa8LPK6uPkHUXVs4KLUwa4FmZnt")
        // First with downloads of the validator list, then with the list already kept, as on most runs.
        val kept = MemoryStorage()
        testkit.PartContract.check(testkit.PartFixture({ SolanaPart() }, ::reply, expected, 0, mutations = 10))
        val raw = object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) = HttpReply(200, reply(url, jsonBody)!!) }
        assertEquals(ResultStatus.VERIFIED, PartHost(raw, { kept }, JvmEd25519Verifier(), pause = {}).run(SolanaPart(), null).result.status)
        val list = kept.read("rank-map")!!
        testkit.PartContract.check(testkit.PartFixture({ SolanaPart() }, ::reply, expected, 0, mutations = 150,
            storage = { MemoryStorage().apply { write("rank-map", list) } }))
    }

    @Test fun `stored list is reused only for its epoch and only if intact`() {
        val storage = MemoryStorage(); val store = StoredRankMap(storage)
        store.save(RankMap(1115, 7, listOf(RankMember(0, "vote", "node", ByteArray(48) { 1 }, 7))))
        assertEquals(7L, store.load(1115)!!.members.single().stake); assertNull(store.load(1116))
        storage.write("rank-map", storage.read("rank-map")!!.replace("vote", "evil")); assertNull(store.load(1115))
    }

    @Test fun `certificate published a moment later is fetched once more`() {
        val fixture = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        val late = com.google.gson.JsonParser.parseString(certificate).asJsonObject.apply { add("finalization", com.google.gson.JsonNull.INSTANCE) }.toString()
        var reads = 0
        val http = object : RpcJsonTransport by fixture {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) =
                if (url.contains("/478807913.json") && reads++ == 0) RpcResponse(200, late.toByteArray()) else fixture.get(url, timeoutSeconds, maxBytes)
        }
        val cache = object : RankMapCache { var m: RankMap? = null; override fun load(epoch: Long) = m; override fun save(map: RankMap) { m = map } }
        val r = SolanaLive.check(http, cache, 0, SignatureVerifier { _, _, _, _ -> false }, {})
        assertEquals(ResultStatus.VERIFIED, r.result.status, r.result.reasons.toString())
        assertEquals(2, reads)
    }

    @Test fun `damaged saved rank map is replaced by a fresh cross check`() {
        val cache = object : RankMapCache {
            var saved = RankMap(1108, 5, listOf(RankMember(0, "v", "n", ByteArray(48), 4)))
            override fun load(epoch: Long) = saved
            override fun save(map: RankMap) { saved = map }
        }
        val transport = FixtureTransport(certificate, pipeRankMap, rpcRankMap)
        assertEquals(ResultStatus.VERIFIED, SolanaLive.check(transport, cache, 0, SignatureVerifier { _, _, _, _ -> false }).result.status)
        assertEquals(646, cache.saved.members.size)
    }

    private fun adapter(http: HttpGetTransport) = SolanaAlpenglowAdapter(
        SolanaAlpenglowConfig(
            certificateSources=listOf(base),
            rankMapSources=listOf(base, "https://api.mainnet-beta.solana.com"),
            dataLimitBytes=2_000_000
        ), http
    )

    private fun runVerification(http: HttpGetTransport): VerificationResult {
        val adapter = adapter(http)
        val trust = adapter.refreshTrust(TrustSnapshot(1108, emptyList(), chainIdentifier="solana:mainnet-beta"))
        return VerificationEngine(SignatureVerifier { _, _, _, _ -> false }, evidenceVerifiers=listOf(adapter.evidenceVerifier)).verify(adapter, trust)
    }

    private fun resource(path: String) = javaClass.classLoader.getResource(path)!!.readText()

    private class FixtureTransport(
        private val certificate: String,
        private val pipeRankMap: String,
        private val rpcRankMap: String
    ) : RpcJsonTransport {
        var rankMapReads = 0
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse = when {
            url.endsWith("/index.json") -> RpcResponse(200, """{"cluster":"mainnet-beta","newest_finalized":{"slot":478807913,"block_id":"JC3qWSbzDZkjkrhnY8wKrm62ndh8oz46eQzUFyH24upR"}}""".toByteArray())
            url.contains("/478807913.json") -> RpcResponse(200, certificate.toByteArray())
            url.contains("/voters/1108.json") -> { rankMapReads++; RpcResponse(200, pipeRankMap.toByteArray()) }
            else -> error("Unexpected URL $url")
        }
        override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
            rankMapReads++
            return RpcResponse(200, rpcRankMap.toByteArray())
        }
    }

    private class FakeConnection(url: URL, private val code: Int, private val text: String) : HttpURLConnection(url) {
        init { instanceFollowRedirects = false }
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getInputStream() = ByteArrayInputStream(text.toByteArray())
        override fun getErrorStream() = if (code >= 400) ByteArrayInputStream(text.toByteArray()) else null
    }
}
