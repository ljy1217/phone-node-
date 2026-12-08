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

    private fun config(checkpointHash: String = BASE_HASH, confirmationDepth: Int = 1,
        maxHeadersPerRun: Int = 2016, dataLimitBytes: Long = 2_000_000) = BitcoinLiveConfig(
        sources, BASE, checkpointHash, confirmationDepth, maxHeadersPerRun, dataLimitBytes)

    private fun chain(size: Int): List<ByteArray> = REAL_HEADERS.take(size + 1)

    private fun makeHeader(previousDisplayHash: String, bits: Long, timestamp: Long): ByteArray {
        val b = ByteArray(80)
        put32(b, 0, 1)
        BitcoinHeader.hexToBytes(previousDisplayHash).reversedArray().copyInto(b, 4)
        ByteArray(32) { it.toByte() }.copyInto(b, 36)
        put32(b, 68, timestamp)
        put32(b, 72, bits)
        var nonce = 0L
        while (true) {
            put32(b, 76, nonce)
            if (runCatching { BitcoinPowVerifier.checkProofOfWork(BitcoinHeader.fromBytes(b)) }.isSuccess) return b.copyOf()
            nonce++
        }
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Long) { repeat(4) { bytes[offset + it] = (value ushr (it * 8)).toByte() } }

    private class FakeHttp(private val chain: List<ByteArray>, private val disagreeTip: Boolean = false) : HttpGetTransport {
        private val parsed = chain.map(BitcoinHeader::fromBytes)
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
            val index = sourcesForTest.indexOfFirst { url.startsWith(it) }
            val path = url.removePrefix(sourcesForTest[index])
            val body = when {
                path == "/blocks/tip/height" -> (BASE + if (disagreeTip && index == 1) chain.lastIndex - 1 else chain.lastIndex).toString()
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
