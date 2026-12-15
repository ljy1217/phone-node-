package bitcoin

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class BitcoinLiveAdapterTest {
    private val sources = listOf("https://one.example/api", "https://two.example/api")

    @Test fun twoSourcesAgreeAndProvideConfirmedHeaderEvidence() {
        val chain = chain(6)
        val adapter = BitcoinLiveAdapter(config(confirmationDepth = 2), FakeHttp(chain))
        val point = adapter.latestFinalized()
        assertEquals(BASE + 5, point.height)
        val fetched = adapter.fetchEvidence(point)
        assertNotNull(fetched.evidence)
        assertTrue(fetched.reasons.isEmpty())
        assertEquals(6, (fetched.evidence as FinalityEvidence.WorkHeaders).headers.size)
        val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(BASE, BASE_HASH),
            chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val assessment = BitcoinWorkHeadersEvidenceVerifier().assess(fetched.evidence!!, trust, SignatureVerifier { _, _, _, _ -> false })
        assertEquals(1, assessment.acceptedWeight)
    }

    @Test fun configRequiresDistinctHttpsHostsAndCaps() {
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveConfig(listOf("http://one.example/api", sources[1]), 0, BitcoinPowTest.GENESIS_HASH) }
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveConfig(listOf(sources[0], "https://one.example/api"), 0, BitcoinPowTest.GENESIS_HASH) }
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveConfig(sources, 0, BitcoinPowTest.GENESIS_HASH, maxHeadersPerRun = 2017) }
    }

    @Test fun rejectsSourceDisagreement() {
        val chain = chain(6)
        val fake = FakeHttp(chain, disagreeTip = true)
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveAdapter(config(), fake).latestFinalized() }
    }

    @Test fun rejectsUnconfirmedTipAndInsufficientSources() {
        val chain = chain(3)
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveAdapter(config(confirmationDepth = 10), FakeHttp(chain)).latestFinalized() }
        val one = object : HttpGetTransport { override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = RpcResponse(200, "3".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { BitcoinLiveAdapter(config(), one).latestFinalized() }
    }

    @Test fun rejectsHttpErrorsAndRedirects() {
        listOf(301, 503).forEach { status ->
            val fake = object : HttpGetTransport { override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = RpcResponse(status, byteArrayOf()) }
            assertThrows(IllegalArgumentException::class.java) { BitcoinLiveAdapter(config(), fake).latestFinalized() }
        }
    }

    @Test fun aggregateByteCapIsEnforced() {
        val huge = object : HttpGetTransport { override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = RpcResponse(200, ByteArray((maxBytes + 1).coerceAtMost(2_000_001).toInt())) }
        val adapter = BitcoinLiveAdapter(config(dataLimitBytes = 1024), huge)
        assertThrows(IllegalArgumentException::class.java) { adapter.latestFinalized() }
    }

    @Test fun boundedReaderRejectsResponseLargerThanLimit() {
        assertThrows(IllegalStateException::class.java) {
            UrlGetTransport.readBounded(ByteArrayInputStream(ByteArray(5)), 4)
        }
        assertArrayEquals(ByteArray(4), UrlGetTransport.readBounded(ByteArrayInputStream(ByteArray(4)), 4))
    }

    @Test fun targetOutputNeverExceedsPerRunLimit() {
        val chain = chain(20)
        val adapter = BitcoinLiveAdapter(config(maxHeadersPerRun = 3, confirmationDepth = 1), FakeHttp(chain))
        assertEquals(BASE + 3, adapter.latestFinalized().height)
    }

    @Test fun rejectsInvalidCheckpointHashAtFetch() {
        val chain = chain(6)
        val adapter = BitcoinLiveAdapter(config(checkpointHash = "01".repeat(32)), FakeHttp(chain))
        val point = adapter.latestFinalized()
        val fetched = adapter.fetchEvidence(point)
        assertNull(fetched.evidence)
        assertTrue(fetched.reasons.any { it.contains("TRUST_CHECKPOINT_MISMATCH") || it.contains("CHECKPOINT_SOURCE_DISAGREEMENT") })
    }

    @Test fun batchReconstructionRejectsBlockIdMismatch() {
        val chain = chain(6)
        val delegate = FakeHttp(chain)
        val corrupt = object : HttpGetTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
                val response = delegate.get(url, timeoutSeconds, maxBytes)
                return if (url.contains("/blocks/")) RpcResponse(200, response.body.toString(Charsets.UTF_8)
                    .replace(Regex("\\\"id\\\":\\\"[0-9a-f]{64}\\\""), "\\\"id\\\":\\\"${"ff".repeat(32)}\\\"").toByteArray()) else response
            }
        }
        val adapter = BitcoinLiveAdapter(config(confirmationDepth = 2), corrupt)
        val result = adapter.fetchEvidence(adapter.latestFinalized())
        assertNull(result.evidence)
        assertTrue(result.reasons.any { it.contains("BATCH_BLOCK_ID_MISMATCH") })
    }

    @Test fun incompleteBatchFieldsFallBackToSingleHeaderEndpoints() {
        val delegate = FakeHttp(chain(6))
        val incomplete = object : HttpGetTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
                val response = delegate.get(url, timeoutSeconds, maxBytes)
                return if (url.contains("/blocks/")) RpcResponse(200, response.body.toString(Charsets.UTF_8)
                    .replace(Regex(",\\\"nonce\\\":\\d+"), "").toByteArray()) else response
            }
        }
        val adapter = BitcoinLiveAdapter(config(confirmationDepth = 2), incomplete)
        assertNotNull(adapter.fetchEvidence(adapter.latestFinalized()).evidence)
    }

    @Test fun secondarySampleMismatchFails() {
        val delegate = FakeHttp(chain(6))
        val target = BASE + 5
        var targetReads = 0
        val changedSample = object : HttpGetTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
                val response = delegate.get(url, timeoutSeconds, maxBytes)
                if (url.startsWith("https://two.example/api/block-height/$target")) {
                    targetReads++
                    if (targetReads > 1) return RpcResponse(200, "ff".repeat(32).toByteArray())
                }
                return response
            }
        }
        val adapter = BitcoinLiveAdapter(config(confirmationDepth = 2), changedSample)
        val result = adapter.fetchEvidence(adapter.latestFinalized())
        assertNull(result.evidence)
        assertTrue(result.reasons.any { it.contains("SECONDARY_SAMPLE_MISMATCH") })
    }

    @Test fun requestCapStopsAndExposesVerifiedResumeCandidate() {
        val adapter = BitcoinLiveAdapter(
            BitcoinLiveConfig(sources, BASE, BASE_HASH, confirmationDepth = 2, maxRequestsPerRun = 8), FakeHttp(chain(20))
        )
        val point = adapter.latestFinalized()
        val result = adapter.fetchEvidence(point)
        assertNull(result.evidence)
        assertTrue(adapter.requestUsage() <= 8)
        assertTrue(adapter.shouldContinueNextRun)
        assertEquals(BASE, adapter.nextCheckpointCandidate?.height)
        assertTrue(result.reasons.contains("다음 실행에서 이어서"))
    }

    @Test fun retries429OnceAndCountsBothRequests() {
        val delegate = FakeHttp(chain(6))
        var throttled = false
        var calls = 0
        val with429 = object : HttpGetTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
                calls++
                if (!throttled && url.endsWith("/blocks/tip/height")) { throttled = true; return RpcResponse(429, "busy".toByteArray()) }
                return delegate.get(url, timeoutSeconds, maxBytes)
            }
        }
        val adapter = BitcoinLiveAdapter(config(confirmationDepth = 2), with429)
        val point = adapter.latestFinalized()
        assertNotNull(adapter.fetchEvidence(point).evidence)
        assertEquals(calls, adapter.requestUsage())
    }

    private fun config(checkpointHash: String = BASE_HASH, confirmationDepth: Int = 1,
        maxHeadersPerRun: Int = 2016, dataLimitBytes: Long = 2_000_000) = BitcoinLiveConfig(
        sources, BASE, checkpointHash, confirmationDepth, maxHeadersPerRun, dataLimitBytes)

    private fun chain(size: Int): List<ByteArray> = REAL_HEADERS.take(size + 1)

    private class FakeHttp(private val chain: List<ByteArray>, private val disagreeTip: Boolean = false) : HttpGetTransport {
        private val parsed = chain.map(BitcoinHeader::fromBytes)
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
            val index = sourcesForTest.indexOfFirst { url.startsWith(it) }
            val path = url.removePrefix(sourcesForTest[index])
            val body = when {
                path == "/blocks/tip/height" -> (BASE + if (disagreeTip && index == 1) chain.lastIndex - 1 else chain.lastIndex).toString()
                path.startsWith("/blocks/") -> {
                    val start = minOf(path.substringAfterLast('/').toInt() - BASE.toInt(), parsed.lastIndex)
                    (start downTo maxOf(start - 9, 0)).joinToString(prefix = "[", postfix = "]") { i ->
                        val h = parsed[i]
                        "{\"id\":\"${h.hash}\",\"height\":${BASE + i},\"version\":${h.version},\"previousblockhash\":\"${h.previousHash}\",\"merkle_root\":\"${h.merkleRoot}\",\"timestamp\":${h.timestamp},\"bits\":${h.bits},\"nonce\":${h.nonce}}"
                    }
                }
                path.startsWith("/block-height/") -> {
                    val height = (path.substringAfterLast('/').toLong() - BASE).toInt()
                    if (disagreeTip && index == 1 && height == chain.lastIndex - 1) "ff".repeat(32)
                    else parsed.getOrNull(height)?.hash ?: error("height $height unavailable")
                }
                path.startsWith("/block/") && path.endsWith("/header") -> {
                    val hash = path.removePrefix("/block/").removeSuffix("/header")
                    parsed.firstOrNull { it.hash == hash }?.raw?.joinToString("") { "%02x".format(it.toInt() and 255) } ?: error("header missing")
                }
                else -> error("unknown URL $url")
            }
            val bytes = body.toByteArray()
            if (bytes.size > maxBytes) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE")
            return RpcResponse(200, bytes)
        }
        companion object { val sourcesForTest = listOf("https://one.example/api", "https://two.example/api") }
    }

    companion object {
        const val BASE = 836_640L
        const val BASE_HASH = "0000000000000000000039728b715f07b8bfddb8f3fdce8b8481c28834e07b4b"
        val REAL_HEADERS: List<ByteArray> by lazy {
            val f = sequenceOf("../../test-vectors/bitcoin", "test-vectors/bitcoin").map { java.io.File(it, "mainnet-headers-836640-838662.hex") }.first { it.isFile }
            f.readLines().filter { it.isNotBlank() }.map { BitcoinHeader.hexToBytes(it.trim()) }
        }
    }
}
