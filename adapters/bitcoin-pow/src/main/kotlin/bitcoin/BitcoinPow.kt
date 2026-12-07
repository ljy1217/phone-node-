package bitcoin

import core.*
import java.math.BigInteger
import java.security.MessageDigest

data class BitcoinCheckpoint(val height: Long, val hash: String)
data class BitcoinHeader(val height: Long, val raw: ByteArray) {
    init { require(raw.size == 80) { "Bitcoin header must be exactly 80 bytes" } }
    val hashBytes: ByteArray get() = BitcoinPowVerifier.sha256d(raw)
    val hash: String get() = hashBytes.reversedArray().bytesHex()
    val previousHash: ByteArray get() = raw.copyOfRange(4, 36)
    val timestamp: Long get() = readU32le(raw, 68)
    val bits: Long get() = readU32le(raw, 72)
}
data class BitcoinChainAssessment(val checkpoint: BitcoinCheckpoint, val finalized: FinalizedPoint,
                                  val tip: FinalizedPoint, val cumulativeWork: BigInteger,
                                  val headersChecked: Int, val depth: Int)

/** Bitcoin mainnet header-only verifier. The caller supplies an independently trusted checkpoint. */
class BitcoinPowVerifier(private val checkpoint: BitcoinCheckpoint, private val confirmationDepth: Int = 6) {
    init { require(confirmationDepth >= 1) }
    private val powLimit = BigInteger.ONE.shiftLeft(224).subtract(BigInteger.ONE)
    private val two256 = BigInteger.ONE.shiftLeft(256)

    fun verify(rawHeaders: List<ByteArray>): BitcoinChainAssessment {
        require(rawHeaders.isNotEmpty()) { "HEADER_CHAIN_EMPTY" }
        val first = BitcoinHeader(checkpoint.height, rawHeaders.first())
        require(first.hash == checkpoint.hash.lowercase()) { "CHECKPOINT_HASH_MISMATCH" }
        var prev = first
        var work = BigInteger.ZERO
        val parsed = ArrayList<BitcoinHeader>(rawHeaders.size)
        parsed += first
        for (i in 1 until rawHeaders.size) {
            val height = checkpoint.height + i
            val h = BitcoinHeader(height, rawHeaders[i])
            require(h.previousHash.contentEquals(prev.hashBytes)) { "PREVIOUS_HASH_MISMATCH@$height" }
            val target = decodeCompact(h.bits)
            require(target.signum() > 0 && target <= powLimit) { "TARGET_OUT_OF_RANGE@$height" }
            val expected = expectedBits(height, parsed, h)
            require(h.bits == expected) { "UNEXPECTED_BITS@$height" }
            val hashValue = BigInteger(1, h.hashBytes.reversedArray())
            require(hashValue <= target) { "PROOF_OF_WORK_INVALID@$height" }
            work += two256.divide(target + BigInteger.ONE)
            parsed += h
            prev = h
        }
        require(parsed.size > confirmationDepth) { "SHORT_FAKE_CHAIN" }
        val tip = parsed.last()
        val finalized = parsed[parsed.lastIndex - confirmationDepth]
        return BitcoinChainAssessment(checkpoint, FinalizedPoint(finalized.height, finalized.hash),
            FinalizedPoint(tip.height, tip.hash), work, parsed.size - 1, (tip.height - finalized.height).toInt())
    }

    private fun expectedBits(height: Long, prior: List<BitcoinHeader>, current: BitcoinHeader): Long {
        if (height % RETARGET_INTERVAL != 0L) return prior.last().bits
        val firstHeight = height - RETARGET_INTERVAL
        val first = prior.firstOrNull { it.height == firstHeight }
            ?: throw IllegalArgumentException("RETARGET_CONTEXT_MISSING@$height")
        val last = prior.last()
        val actual = (last.timestamp - first.timestamp).coerceIn(TARGET_TIMESPAN / 4, TARGET_TIMESPAN * 4)
        val oldTarget = decodeCompact(last.bits)
        val adjusted = (oldTarget * BigInteger.valueOf(actual) / BigInteger.valueOf(TARGET_TIMESPAN)).min(powLimit)
        return encodeCompact(adjusted)
    }

    fun decodeCompact(bits: Long): BigInteger {
        val size = (bits ushr 24).toInt()
        val word = bits and 0x007fffffL
        require(bits and 0x00800000L == 0L) { "NEGATIVE_COMPACT_TARGET" }
        require(word != 0L) { "ZERO_COMPACT_TARGET" }
        return if (size <= 3) BigInteger.valueOf(word ushr (8 * (3 - size)))
        else BigInteger.valueOf(word).shiftLeft(8 * (size - 3))
    }

    private fun encodeCompact(target: BigInteger): Long {
        var size = (target.bitLength() + 7) / 8
        var compact = if (size <= 3) target.toLong() shl (8 * (3 - size)) else target.shiftRight(8 * (size - 3)).toLong()
        if (compact and 0x00800000L != 0L) { compact = compact ushr 8; size++ }
        return (size.toLong() shl 24) or (compact and 0x007fffffL)
    }

    companion object {
        const val RETARGET_INTERVAL = 2016L
        const val TARGET_TIMESPAN = 1_209_600L
        fun sha256d(bytes: ByteArray): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(md.digest(bytes))
        }
        fun fromHexLines(lines: List<String>) = lines.filter { it.isNotBlank() }.map { hexBytes(it.trim()) }
        fun hexBytes(s: String): ByteArray { require(s.length % 2 == 0); return s.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
    }
}

private fun readU32le(b: ByteArray, at: Int): Long = (b[at].toLong() and 255) or ((b[at+1].toLong() and 255) shl 8) or
    ((b[at+2].toLong() and 255) shl 16) or ((b[at+3].toLong() and 255) shl 24)
private fun ByteArray.bytesHex() = joinToString("") { "%02x".format(it) }

/** Extension verifier that bridges the fixed core port without editing core/. */
class BitcoinWorkHeadersEvidenceVerifier(private val confirmationDepth: Int = 6) : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence) = evidence is FinalityEvidence.WorkHeaders
    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is FinalityEvidence.WorkHeaders)
        val cp = trust.checkpoint ?: throw IllegalArgumentException("TRUSTED_CHECKPOINT_REQUIRED")
        require(trust.chainIdentifier == BITCOIN_MAINNET_GENESIS) { "CHAIN_IDENTIFIER_MISMATCH" }
        val assessment = BitcoinPowVerifier(BitcoinCheckpoint(cp.height, cp.blockHash), confirmationDepth).verify(evidence.headers)
        require(assessment.finalized == evidence.checkpoint) { "FINALIZED_CHECKPOINT_MISMATCH" }
        val digest = sha256(evidence.headers.fold(ByteArray(0)) { a, b -> a + b })
        // The core applies its generic 2/3 extension gate. Bitcoin's actual acceptance
        // rules have already been checked above using target, cumulative work and depth.
        return EvidenceAssessment(assessment.finalized, digest, 1, 1, reasons = emptyList())
    }
    companion object { const val BITCOIN_MAINNET_GENESIS = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f" }
}

class BitcoinPowAdapter(private val trustedCheckpoint: BitcoinCheckpoint,
                         private val headers: List<ByteArray>, private val confirmationDepth: Int = 6,
                         private val rpcSetHash: String = sha256("offline-vector-source")) : ChainAdapter {
    override val adapterId = "bitcoin-pow"
    private val assessment by lazy { BitcoinPowVerifier(trustedCheckpoint, confirmationDepth).verify(headers) }
    override fun latestFinalized() = assessment.finalized
    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        val evidence = FinalityEvidence.WorkHeaders(point, headers, "bitcoin-mainnet-compact-target", rpcSetHash, BitcoinWorkHeadersEvidenceVerifier.BITCOIN_MAINNET_GENESIS)
        return EvidenceFetch(evidence, DataUsage(headers.sumOf { it.size.toLong() }, headers.size.toLong() * 80), emptyList(), listOf(rpcSetHash))
    }
    override fun refreshTrust(current: TrustSnapshot) = current
    override fun dataUsage() = DataUsage(headers.sumOf { it.size.toLong() }, headers.size.toLong() * 80)
}
