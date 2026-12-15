package bitcoin

import core.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

class BitcoinLiveConfig @JvmOverloads constructor(
    sources: List<String>,
    val checkpointHeight: Long,
    checkpointHash: String,
    val confirmationDepth: Int = 6,
    val maxHeadersPerRun: Int = 2016,
    val dataLimitBytes: Long = 2_000_000,
    val timeoutSeconds: Long = 10,
    val maxRequestsPerRun: Int = 300
) {
    val sources: List<String> = sources.map { normalizeSource(it) }
    val checkpointHash: String = checkpointHash.lowercase(Locale.ROOT)

    init {
        require(this.sources.size in 2..3) { "TWO_OR_THREE_ESPLORA_SOURCES_REQUIRED" }
        require(this.sources.distinct().size == this.sources.size) { "DUPLICATE_ESPLORA_SOURCE" }
        require(this.sources.map { URI(it).host.lowercase(Locale.ROOT) }.distinct().size == this.sources.size) { "ESPLORA_HOSTS_MUST_BE_DISTINCT" }
        require(checkpointHeight >= 0) { "CHECKPOINT_HEIGHT_INVALID" }
        require(this.checkpointHash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        require(confirmationDepth in 1..10_000) { "CONFIRMATION_DEPTH_INVALID" }
        require(maxHeadersPerRun in 1..2016) { "MAX_HEADERS_PER_RUN_INVALID" }
        require(dataLimitBytes in 1..2_000_000L) { "DATA_LIMIT_INVALID" }
        require(timeoutSeconds in 1..60) { "TIMEOUT_INVALID" }
        require(maxRequestsPerRun in 8..10_000) { "MAX_REQUESTS_INVALID" }
    }

    companion object {
        private fun normalizeSource(source: String): String {
            val value = source.trim().trimEnd('/')
            val uri = runCatching { URI(value) }.getOrElse { throw IllegalArgumentException("SOURCE_URL_INVALID") }
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank()) { "HTTPS_SOURCE_REQUIRED" }
            require(uri.userInfo == null && uri.query == null && uri.fragment == null) { "SOURCE_URL_COMPONENT_NOT_ALLOWED" }
            require(uri.path.isNullOrEmpty() || uri.path == "/api" || uri.path.endsWith("/api")) { "ESPLORA_API_BASE_REQUIRED" }
            return value
        }
    }
}

data class RpcResponse(val status: Int, val body: ByteArray)

fun interface HttpGetTransport {
    fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse
}

/** HTTPS GET implementation with redirect following disabled and a strict response cap. */
object UrlGetTransport : HttpGetTransport {
    override fun get(url: String, timeoutSeconds: Long, maxBytes: Long): RpcResponse {
        require(maxBytes >= 0 && maxBytes < Int.MAX_VALUE) { "RESPONSE_LIMIT_INVALID" }
        val uri = URI(url)
        require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null) { "HTTPS_URL_REQUIRED" }
        val connection = URL(url).openConnection() as? HttpsURLConnection ?: error("HTTPS_CONNECTION_REQUIRED")
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = Math.toIntExact(timeoutSeconds * 1000)
        connection.readTimeout = Math.toIntExact(timeoutSeconds * 1000)
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "text/plain")
        connection.setRequestProperty("User-Agent", "PublicPhoneVerifier/BitcoinHeaders")
        // Connect timeouts apply per address, so a blocked server could hold a run for minutes without this.
        val deadline = DEADLINES.schedule({ connection.disconnect() }, timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
        return try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = if (stream == null) ByteArray(0) else stream.use { readBounded(it, maxBytes) }
            RpcResponse(status, body)
        } finally {
            deadline.cancel(false)
            connection.disconnect()
        }
    }

    private val DEADLINES = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bitcoin-deadline").apply { isDaemon = true } }

    internal fun readBounded(stream: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192).toInt())
        val buffer = ByteArray(8192)
        var remaining = maxBytes + 1
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        val result = out.toByteArray()
        if (result.size.toLong() > maxBytes) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE")
        return result
    }
}

private data class PlannedPoint(val point: FinalizedPoint, val tipHeights: List<Long>, val endpointIndexes: List<Int>)

/** Reads Esplora block-height/header endpoints from 2–3 independent HTTPS sources. */
class BitcoinLiveAdapter @JvmOverloads constructor(
    private val config: BitcoinLiveConfig,
    private val http: HttpGetTransport = UrlGetTransport,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    /** The checkpoint header kept from the last verified run; used only if it hashes to the checkpoint. */
    private val savedAnchor: ByteArray? = null
) : ChainAdapter {
    override val adapterId: String = "bitcoin-pow-mainnet-v1"
    private var usedBytes: Long = 0
    private var requestCount: Int = 0
    private val usedSources = linkedSetOf<String>()
    private val batchCache = mutableMapOf<Long, List<BatchItem>?>()
    private var plan: PlannedPoint? = null
    /** Highest checkpoint candidate fully verified during the most recent fetch. */
    @Volatile var nextCheckpointCandidate: FinalizedPoint? = null
        private set
    @Volatile var shouldContinueNextRun: Boolean = false
        private set

    fun requestUsage(): Int = requestCount
    /** Header of the point verified last, to be kept as the next run's anchor. */
    @Volatile var verifiedHeader: ByteArray? = null
        private set

    @Synchronized override fun latestFinalized(): FinalizedPoint {
        resetRun()
        val tips = mutableMapOf<Int, Long>()
        // Two answering sources are compared; a third one is a spare, asked only when an earlier one does not answer.
        config.sources.indices.forEach { index ->
            if (tips.size < 2) runCatching { tips[index] = get(config.sources[index], "/blocks/tip/height").trim().toLong() }
        }
        require(tips.size >= 2) { "TWO_TIP_SOURCES_REQUIRED" }
        val orderedTips = tips.values.sorted()
        val quorumTip = orderedTips[(orderedTips.size - 2).coerceAtLeast(0)]
        val confirmationTarget = quorumTip - config.confirmationDepth + 1
        require(confirmationTarget >= config.checkpointHeight) { "TIP_BEFORE_TRUST_CHECKPOINT" }
        val upper = Math.addExact(config.checkpointHeight, config.maxHeadersPerRun.toLong())
        val targetHeight = minOf(confirmationTarget, upper)
        val hashBySource = mutableMapOf<Int, String>()
        tips.keys.forEach { index -> runCatching { hashBySource[index] = getBlockHash(config.sources[index], targetHeight) } }
        val agreed = quorum(hashBySource, "TARGET_BLOCK_HASH_DISAGREEMENT")
        require(agreed.value.matches(Regex("[0-9a-fA-F]{64}"))) { "TARGET_BLOCK_HASH_INVALID" }
        val selectedTips = agreed.sources.mapNotNull(tips::get)
        require(selectedTips.size >= 2 && selectedTips.minOrNull()!! >= targetHeight + config.confirmationDepth - 1) { "CONFIRMATION_DEPTH_NOT_MET" }
        return FinalizedPoint(targetHeight, agreed.value.lowercase(Locale.ROOT)).also {
            plan = PlannedPoint(it, selectedTips, agreed.sources)
        }
    }

    @Synchronized override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        val reasons = mutableListOf<String>()
        return try {
            val planned = plan ?: throw IllegalStateException("LATEST_FINALIZED_NOT_CALLED")
            require(point == planned.point) { "FINALIZED_POINT_CHANGED" }
            require(point.height > config.checkpointHeight) { "NO_NEW_CONFIRMED_HEADERS" }

            nextCheckpointCandidate = FinalizedPoint(config.checkpointHeight, config.checkpointHash)
            shouldContinueNextRun = false
            batchCache.clear()
            val primary = planned.endpointIndexes.first()
            val primarySource = config.sources[primary]
            // Every agreeing source must place the pinned hash at the checkpoint height.
            val secondary = planned.endpointIndexes.drop(1)
            // With a saved header this is skipped: the new headers must link back to that exact hash anyway.
            val kept = savedAnchor?.let { runCatching { BitcoinHeader.fromBytes(it) }.getOrNull() }?.takeIf { it.hash == config.checkpointHash }
            if (kept == null) planned.endpointIndexes.forEach { i ->
                require(getBlockHash(config.sources[i], config.checkpointHeight).equals(config.checkpointHash, true)) {
                    if (i == primary) "TRUST_CHECKPOINT_MISMATCH" else "CHECKPOINT_SOURCE_DISAGREEMENT"
                }
            }
            // One source is enough here: the header must hash to the pinned checkpoint hash.
            val anchorHeader = kept ?: getHeaderByHash(primarySource, config.checkpointHash)
            require(anchorHeader.hash.equals(config.checkpointHash, true)) { "TRUST_CHECKPOINT_HEADER_HASH_MISMATCH" }
            BitcoinPowVerifier.checkProofOfWork(anchorHeader)

            val forwardHeaders = ArrayList<BitcoinHeader>()
            val retargetContexts = linkedMapOf<Long, ByteArray>()
            var height = config.checkpointHeight + 1
            // Each header is checked once, starting from the last verified one.
            var verifiedHeight = config.checkpointHeight
            var verifiedHeader = anchorHeader
            var pending = ArrayList<BitcoinHeader>()
            var chainWork = anchorHeader.work
            while (height <= point.height) {
                if (height % BitcoinPowVerifier.RETARGET_INTERVAL == 0L) {
                    val contextHeight = height - BitcoinPowVerifier.RETARGET_INTERVAL
                    val context = getHeaderAtHeight(primarySource, contextHeight)
                    retargetContexts[contextHeight] = context.raw
                }
                val header = getHeaderAtHeight(primarySource, height)
                if (height == point.height || height % 144L == 0L) {
                    secondary.forEach { i ->
                        val otherHash = getBlockHash(config.sources[i], height)
                        require(otherHash.equals(header.hash, true)) { "SECONDARY_SAMPLE_MISMATCH:$height" }
                    }
                }
                forwardHeaders += header
                pending += header
                if (height % 10L == 0L || height == point.height) {
                    val segment = BitcoinPowVerifier.verify((listOf(verifiedHeader) + pending).map { it.raw },
                        verifiedHeight, verifiedHeader.hash, retargetContexts)
                    chainWork = chainWork.add(segment.chainWork).subtract(verifiedHeader.work)
                    verifiedHeight = height
                    verifiedHeader = segment.finalHeader
                    pending = ArrayList()
                    nextCheckpointCandidate = FinalizedPoint(height, verifiedHeader.hash)
                }
                height++
            }
            val allHeaders = listOf(anchorHeader) + forwardHeaders
            require(verifiedHeight == point.height && verifiedHeader.hash.equals(point.blockHash, true)) { "FINALIZED_HASH_MISMATCH" }
            nextCheckpointCandidate = point
            this.verifiedHeader = verifiedHeader.raw.copyOf()
            val meta = BitcoinEvidenceMeta(
                anchorHeight = config.checkpointHeight,
                anchorHash = config.checkpointHash,
                observedTipHeights = planned.tipHeights,
                confirmationDepth = config.confirmationDepth,
                claimedWork = chainWork,
                retargetStartHeaders = retargetContexts
            )
            val fingerprints = planned.endpointIndexes.map { sourceFingerprint(config.sources[it]) }.distinct().sorted()
            val rpcHash = sha256(fingerprints.joinToString("\n"))
            val evidence = FinalityEvidence.WorkHeaders(
                checkpoint = point,
                headers = allHeaders.map { it.raw.copyOf() },
                workTarget = meta.encode(),
                rpcSetHash = rpcHash,
                chainIdentifier = MAINNET_CHAIN_ID
            )
            EvidenceFetch(evidence, DataUsage(usedBytes, config.dataLimitBytes), emptyList(), fingerprints)
        } catch (t: Exception) {
            if (t.message == "REQUEST_LIMIT_REACHED") shouldContinueNextRun = true
            reasons += (t.message ?: t.javaClass.simpleName)
            if (shouldContinueNextRun) reasons += "다음 실행에서 이어서"
            EvidenceFetch(null, DataUsage(usedBytes, config.dataLimitBytes), reasons, usedSources.map(::sourceFingerprint).sorted())
        }
    }

    override fun refreshTrust(current: TrustSnapshot): TrustSnapshot = current
    override fun dataUsage(): DataUsage = DataUsage(usedBytes, config.dataLimitBytes)

    private fun resetRun() { usedBytes = 0; requestCount = 0; usedSources.clear(); plan = null; nextCheckpointCandidate = null; shouldContinueNextRun = false }

    private fun get(source: String, path: String): String {
        val url = source + path
        usedSources += source
        var response = attempt(url)
        if (response.status == 429) {
            pause(RETRY_PAUSE_MS)
            response = attempt(url)
        }
        require(response.status == 200) { if (response.status in 300..399) "HTTP_REDIRECT_REJECTED:${response.status}" else "HTTP_STATUS:${response.status}" }
        return response.body.toString(Charsets.UTF_8)
    }

    /** One HTTP attempt; retries count against the same request and byte budgets. */
    private fun attempt(url: String): RpcResponse {
        if (requestCount >= config.maxRequestsPerRun) throw IllegalStateException("REQUEST_LIMIT_REACHED")
        usedBytes = Math.addExact(usedBytes, url.toByteArray(Charsets.UTF_8).size.toLong())
        require(usedBytes <= config.dataLimitBytes) { "DATA_LIMIT_EXCEEDED" }
        requestCount++
        val response = http.get(url, config.timeoutSeconds, config.dataLimitBytes - usedBytes)
        usedBytes = Math.addExact(usedBytes, response.body.size.toLong())
        require(usedBytes <= config.dataLimitBytes) { "DATA_LIMIT_EXCEEDED" }
        return response
    }

    private fun getBlockHash(source: String, height: Long): String = get(source, "/block-height/$height").trim().lowercase(Locale.ROOT)

    private fun getHeaderByHash(source: String, hash: String): BitcoinHeader =
        BitcoinHeader.fromHex(get(source, "/block/$hash/header").trim().lowercase(Locale.ROOT))

    private fun getHeaderAtHeight(source: String, height: Long): BitcoinHeader {
        val batchStart = (height / 10L) * 10L
        // Esplora returns blocks descending from the requested height; match by the
        // explicit height field so a server that clamps a request to its tip is safe too.
        val batch = if (batchCache.containsKey(batchStart)) batchCache[batchStart] else {
            runCatching { parseBatch(get(source, "/blocks/${batchStart + 9L}")) }.getOrNull().also { batchCache[batchStart] = it }
        }
        val entry = batch?.firstOrNull { it.height == height }
        if (entry != null && entry.complete()) {
            val raw = reconstructHeader(entry)
            val header = BitcoinHeader.fromBytes(raw)
            require(header.hash.equals(entry.id, true)) { "BATCH_BLOCK_ID_MISMATCH:$height" }
            return header
        }
        // Older/incomplete Esplora responses fall back to the original hash + raw-header path.
        val hash = getBlockHash(source, height)
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "BLOCK_HASH_INVALID:$height" }
        val header = getHeaderByHash(source, hash)
        require(header.hash.equals(hash, true)) { "HEADER_HASH_DOES_NOT_MATCH_HEIGHT:$height" }
        return header
    }

    private data class BatchItem(val id: String?, val height: Long?, val version: Long?, val previous: String?, val merkle: String?, val timestamp: Long?, val bits: Long?, val nonce: Long?) {
        fun complete() = id != null && height != null && version != null && previous != null && merkle != null &&
            timestamp != null && bits != null && nonce != null
    }
    private fun parseBatch(json: String): List<BatchItem> {
        val objects = FlatJsonObjects.parse(json)
        require(objects.isNotEmpty()) { "BATCH_FIELDS_MISSING" }
        return objects.map { o -> BatchItem(o["id"], o["height"]?.toLongOrNull(), o["version"]?.toLongOrNull()?.let(::unsigned32),
            o["previousblockhash"], o["merkle_root"], o["timestamp"]?.toLongOrNull(), o["bits"]?.toLongOrNull(), o["nonce"]?.toLongOrNull()) }
    }
    /** Block versions are signed 32-bit values in JSON but four raw bytes in the header. */
    private fun unsigned32(value: Long): Long = if (value in Int.MIN_VALUE.toLong()..-1L) value and 0xffff_ffffL else value

    private fun reconstructHeader(b: BatchItem): ByteArray {
        require(b.id?.matches(Regex("[0-9a-fA-F]{64}")) == true && b.height != null && b.version != null && b.previous != null && b.merkle != null && b.timestamp != null && b.bits != null && b.nonce != null) { "BATCH_FIELDS_MISSING" }
        require(b.previous.matches(Regex("[0-9a-fA-F]{64}")) && b.merkle.matches(Regex("[0-9a-fA-F]{64}"))) { "BATCH_FIELDS_INVALID" }
        val raw = ByteArray(80)
        fun u32(offset: Int, value: Long) { require(value in 0..0xffff_ffffL); repeat(4) { raw[offset + it] = (value ushr (it * 8)).toByte() } }
        u32(0,b.version); BitcoinHeader.hexToBytes(b.previous).reversedArray().copyInto(raw,4); BitcoinHeader.hexToBytes(b.merkle).reversedArray().copyInto(raw,36); u32(68,b.timestamp); u32(72,b.bits); u32(76,b.nonce)
        return raw
    }

    private data class Agreement(val value: String, val sources: List<Int>)
    private fun quorum(values: Map<Int, String>, errorCode: String): Agreement {
        val groups = values.entries.groupBy { it.value }.entries.sortedByDescending { it.value.size }
        val best = groups.firstOrNull() ?: error(errorCode)
        require(best.value.size >= 2 && (groups.size == 1 || groups[1].value.size < best.value.size)) { errorCode }
        return Agreement(best.key, best.value.map { it.key }.sorted())
    }

    companion object {
        const val MAINNET_CHAIN_ID = "bitcoin-mainnet"
        private const val RETRY_PAUSE_MS = 1_000L
        private fun sourceFingerprint(source: String) = sha256(source.lowercase(Locale.ROOT))
        private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/**
 * Reads only the direct string/number fields of each object in a JSON array. Nested values
 * (for example the "extras" block some Esplora servers add) are skipped, never mixed in.
 */
internal object FlatJsonObjects {
    private const val MAX_DEPTH = 32
    private val NUMBER = Regex("-?\\d+")

    fun parse(json: String): List<Map<String, String>> = Cursor(json).array()

    private class Cursor(private val s: String) {
        private var p = 0
        fun array(): List<Map<String, String>> {
            val out = ArrayList<Map<String, String>>()
            expect('[')
            if (peek() == ']') { p++; return finish(out) }
            while (true) {
                out += obj()
                when (next()) { ',' -> Unit; ']' -> return finish(out); else -> fail() }
            }
        }
        private fun finish(out: List<Map<String, String>>): List<Map<String, String>> { space(); if (p != s.length) fail(); return out }
        private fun obj(): Map<String, String> {
            val out = HashMap<String, String>()
            expect('{')
            if (peek() == '}') { p++; return out }
            while (true) {
                if (peek() != '"') fail()
                val key = string()
                expect(':')
                val scalar = value(1)
                if (scalar != null && out.put(key, scalar) != null) fail()
                when (next()) { ',' -> Unit; '}' -> return out; else -> fail() }
            }
        }
        /** Returns a string or integer; everything else is skipped and returns null. */
        private fun value(depth: Int): String? {
            if (depth > MAX_DEPTH) fail()
            when (peek()) {
                '"' -> return string()
                '{' -> { p++; if (peek() == '}') { p++; return null }
                    while (true) { if (peek() != '"') fail(); string(); expect(':'); value(depth + 1)
                        when (next()) { ',' -> Unit; '}' -> return null; else -> fail() } } }
                '[' -> { p++; if (peek() == ']') { p++; return null }
                    while (true) { value(depth + 1); when (next()) { ',' -> Unit; ']' -> return null; else -> fail() } } }
                else -> {
                    val start = p
                    while (p < s.length && s[p] !in ",]} \n\r\t") p++
                    if (p == start) fail()
                    return s.substring(start, p).takeIf(NUMBER::matches)
                }
            }
        }
        private fun string(): String {
            p++
            val out = StringBuilder()
            while (p < s.length) {
                val c = s[p++]
                if (c == '"') return out.toString()
                // Escapes never occur in the fields used here; keep them verbatim.
                out.append(c)
                if (c == '\\') { if (p >= s.length) fail(); out.append(s[p++]) }
            }
            fail()
        }
        private fun space() { while (p < s.length && s[p].isWhitespace()) p++ }
        private fun peek(): Char { space(); return if (p < s.length) s[p] else fail() }
        private fun next(): Char = peek().also { p++ }
        private fun expect(c: Char) { if (next() != c) fail() }
        private fun fail(): Nothing = throw IllegalArgumentException("JSON_INVALID")
    }
}

internal data class BitcoinEvidenceMeta(
    val anchorHeight: Long,
    val anchorHash: String,
    val observedTipHeights: List<Long>,
    val confirmationDepth: Int,
    val claimedWork: BigInteger,
    val retargetStartHeaders: Map<Long, ByteArray>
) {
    fun encode(): String {
        val tips = observedTipHeights.joinToString(",")
        val contexts = retargetStartHeaders.entries.sortedBy { it.key }.joinToString(",") {
            "${it.key}=${it.value.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }}"
        }
        return listOf("BTCWORK1", anchorHeight, anchorHash, confirmationDepth, tips,
            claimedWork.toString(16), contexts).joinToString("|")
    }

    companion object {
        fun parse(text: String): BitcoinEvidenceMeta {
            val fields = text.split('|')
            require(fields.size == 7 && fields[0] == "BTCWORK1") { "BITCOIN_EVIDENCE_FORMAT_INVALID" }
            val contexts = if (fields[6].isBlank()) emptyMap() else fields[6].split(',').associate { entry ->
                val parts = entry.split('=', limit = 2)
                require(parts.size == 2) { "RETARGET_CONTEXT_FORMAT_INVALID" }
                parts[0].toLong() to BitcoinHeader.hexToBytes(parts[1])
            }
            return BitcoinEvidenceMeta(fields[1].toLong(), fields[2].lowercase(Locale.ROOT),
                fields[4].split(',').filter { it.isNotBlank() }.map { it.toLong() }, fields[3].toInt(),
                BigInteger(fields[5], 16), contexts)
        }
    }
}

/** Rechecks proof-of-work, difficulty transitions, checkpoint ancestry, confirmation depth, and accumulated work. */
class BitcoinWorkHeadersEvidenceVerifier : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence): Boolean = evidence is FinalityEvidence.WorkHeaders &&
        evidence.chainIdentifier == BitcoinLiveAdapter.MAINNET_CHAIN_ID && evidence.workTarget.startsWith("BTCWORK1|")

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is FinalityEvidence.WorkHeaders) { "BITCOIN_WORK_HEADERS_REQUIRED" }
        val reasons: List<String> = runCatching<List<String>> {
            require(trust.chainIdentifier == BitcoinLiveAdapter.MAINNET_CHAIN_ID) { "BITCOIN_TRUST_CHAIN_ID_REQUIRED" }
            val metadata = BitcoinEvidenceMeta.parse(evidence.workTarget)
            val trusted = trust.checkpoint ?: error("BITCOIN_TRUST_CHECKPOINT_REQUIRED")
            require(trusted.height == metadata.anchorHeight && trusted.blockHash.equals(metadata.anchorHash, true)) { "TRUST_CHECKPOINT_MISMATCH" }
            require(metadata.observedTipHeights.size >= 2) { "TWO_TIP_HEIGHTS_REQUIRED" }
            require(metadata.confirmationDepth > 0) { "CONFIRMATION_DEPTH_INVALID" }
            val safeHeight = metadata.observedTipHeights.minOrNull()!! - metadata.confirmationDepth + 1
            require(evidence.checkpoint.height <= safeHeight) { "CONFIRMATION_DEPTH_NOT_MET" }
            require(evidence.headers.size.toLong() == evidence.checkpoint.height - metadata.anchorHeight + 1) { "HEADER_COUNT_HEIGHT_MISMATCH" }
            val result = BitcoinPowVerifier.verify(evidence.headers, metadata.anchorHeight, metadata.anchorHash, metadata.retargetStartHeaders)
            require(result.finalHeader.hash.equals(evidence.checkpoint.blockHash, true)) { "EVIDENCE_FINAL_HASH_MISMATCH" }
            require(result.chainWork == metadata.claimedWork) { "CUMULATIVE_WORK_MISMATCH" }
            emptyList<String>()
        }.getOrElse { listOf(it.message ?: it.javaClass.simpleName) }
        val digestInput = buildString {
            append(evidence.chainIdentifier).append('|').append(evidence.rpcSetHash).append('|')
            append(evidence.workTarget).append('|').append(evidence.checkpoint.height).append('|').append(evidence.checkpoint.blockHash)
        }.toByteArray(Charsets.UTF_8) + evidence.headers.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
        val digest = MessageDigest.getInstance("SHA-256").digest(digestInput)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return EvidenceAssessment(evidence.checkpoint, digest,
            acceptedWeight = if (reasons.isEmpty()) 1 else 0, totalWeight = 1, reasons = reasons)
    }
}
