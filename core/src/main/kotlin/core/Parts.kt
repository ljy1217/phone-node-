package core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The plug: everything a part must declare and everything it is given. A part can be a blockchain
 * or any other signed history. It never gets the device key, other parts' data or free network access.
 */
enum class PartKind { CHAIN, INDUSTRY }

data class PartInfo(
    val id: String, val name: String, val kind: PartKind, val version: Int,
    /** Written into every record, so a record always says which network or log it is about; two parts may not share one. */
    val domain: String,
    /** The only servers this part may contact. */
    val hosts: Set<String>,
    val maxBytes: Long = 2_000_000, val maxRequests: Int = 300,
    /** Waits before repeating a request answered with 429 or 503. */
    val retryDelaysMillis: List<Long> = listOf(1_000, 2_000, 4_000)
) {
    init {
        require(id.matches(Regex("[a-z0-9][a-z0-9-]{1,39}"))) { "PART_ID_INVALID" }
        require(name.isNotBlank() && name.length <= 40 && version > 0) { "PART_NAME_OR_VERSION_INVALID" }
        require(domain.matches(Regex("[a-z0-9][a-z0-9:._-]{1,63}"))) { "PART_DOMAIN_INVALID" }
        require(hosts.size <= 8 && hosts.all { it.matches(HOST) }) { "PART_HOST_INVALID" }
        require(maxBytes in 1..4_000_000 && maxRequests in 1..500) { "PART_LIMIT_INVALID" }
        require(retryDelaysMillis.size <= 3 && retryDelaysMillis.all { it in 0..10_000 }) { "PART_RETRY_INVALID" }
    }
    /** Lower-case public names only: no addresses, no local names. */
    private companion object { val HOST = Regex("(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}") }
}

class HttpReply(val status: Int, val body: ByteArray)

/** Real network access, owned by the host. Implementations must not follow redirects. */
interface RawHttp {
    fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long): HttpReply
    fun cancel() {}
}
interface PartHttp {
    fun get(url: String, timeoutSeconds: Long = 10, maxBytes: Long = Long.MAX_VALUE): HttpReply
    fun post(url: String, jsonBody: String, timeoutSeconds: Long = 10, maxBytes: Long = Long.MAX_VALUE): HttpReply
}
/** A part's own small notebook. The host decides where it lives and that nobody else sees it. */
interface PartStorage { fun read(key: String): String?; fun write(key: String, text: String) }
class MemoryStorage : PartStorage {
    private val map = ConcurrentHashMap<String, String>()
    override fun read(key: String) = map[key]
    override fun write(key: String, text: String) { map[key] = text }
}

class PartContext(val info: PartInfo, val http: PartHttp, val storage: PartStorage, val lastVerified: FinalizedPoint?,
                  val signatures: SignatureVerifier, val nowMillis: () -> Long, val pause: (Long) -> Unit)

/** afterSaved is written to the part's storage only once the signed record is safely stored. */
class PartOutcome(val result: VerificationResult, val afterSaved: Map<String, String> = emptyMap())

interface VerificationPart {
    val info: PartInfo
    fun check(context: PartContext): PartOutcome
}

const val NO_NEW_RECORD = "NO_NEW_RECORD"

/** Runs parts one at a time inside their limits and rechecks every result before anyone signs it. */
class PartHost(
    private val raw: RawHttp, private val storageFor: (PartInfo) -> PartStorage, private val signatures: SignatureVerifier,
    private val onRequest: () -> Unit = {}, private val onBytes: (Int) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis, private val pause: (Long) -> Unit = { Thread.sleep(it) }
) {
    @Volatile private var cancelled = false

    fun cancel() { cancelled = true; raw.cancel() }

    fun run(part: VerificationPart, lastVerified: FinalizedPoint?): PartOutcome {
        val gate = Gate(part.info)
        val outcome = try {
            part.check(PartContext(part.info, gate, GuardedStorage(storageFor(part.info)), lastVerified, signatures, nowMillis, pause))
        } catch (e: EvidenceMismatchException) { refuse(ResultStatus.MISMATCH, e.reason) }
        catch (e: Exception) { refuse(ResultStatus.ERROR, e.message ?: e.javaClass.simpleName) }
        catch (e: StackOverflowError) { refuse(ResultStatus.ERROR, "PART_CRASHED:STACK") }
        catch (e: OutOfMemoryError) { refuse(ResultStatus.ERROR, "PART_CRASHED:MEMORY") }
        gate.broken?.let { return refuse(ResultStatus.MISMATCH, it) }
        if (cancelled) return refuse(ResultStatus.UNVERIFIED, "CANCELLED")
        return inspect(part.info, outcome, lastVerified)
    }

    /** Call after the signed record has been stored. */
    fun commit(part: VerificationPart, outcome: PartOutcome) {
        val storage = GuardedStorage(storageFor(part.info))
        outcome.afterSaved.forEach(storage::write)
    }

    private fun inspect(info: PartInfo, outcome: PartOutcome, last: FinalizedPoint?): PartOutcome {
        val result = outcome.result
        if (result.status != ResultStatus.VERIFIED)
            return PartOutcome(VerificationResult(result.status, result.reasons.ifEmpty { listOf(result.status.name) }, null))
        val record = result.record
        return when {
            record == null || !record.isFromEngine() || record.status != ResultStatus.VERIFIED -> refuse(ResultStatus.MISMATCH, "PART_RECORD_NOT_FROM_ENGINE")
            record.chainIdentifier != info.domain || record.adapterName != info.id || record.partVersion != info.version -> refuse(ResultStatus.MISMATCH, "PART_RECORD_IDENTITY_MISMATCH")
            record.slot < 0 || record.blockHash.isBlank() || '\n' in record.blockHash -> refuse(ResultStatus.MISMATCH, "PART_RECORD_INVALID_MISMATCH")
            last == null || record.slot > last.height -> outcome
            record.slot < last.height -> refuse(ResultStatus.MISMATCH, "CHECKPOINT_ROLLBACK")
            !record.blockHash.equals(last.blockHash, true) -> refuse(ResultStatus.MISMATCH, "SAME_POSITION_CONTENT_MISMATCH")
            else -> refuse(ResultStatus.UNVERIFIED, NO_NEW_RECORD)
        }
    }
    private fun refuse(status: ResultStatus, reason: String) = PartOutcome(VerificationResult(status, listOf(reason), null))

    private inner class Gate(private val info: PartInfo) : PartHttp {
        @Volatile var broken: String? = null
        private var bytes = 0L
        private var requests = 0
        override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = send(url, null, timeoutSeconds, maxBytes)
        override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long) = send(url, jsonBody, timeoutSeconds, maxBytes)

        @Synchronized private fun send(url: String, body: String?, timeoutSeconds: Long, maxBytes: Long): HttpReply {
            if (!allowed(url) || (body?.length ?: 0) > 4_096) { broken = "PART_BROKE_NETWORK_RULE_MISMATCH"; throw EvidenceMismatchException(broken!!) }
            var attempt = 0
            while (true) {
                if (cancelled) throw IllegalStateException("CANCELLED")
                if (++requests > info.maxRequests) throw IllegalStateException("REQUEST_LIMIT_REACHED")
                val room = minOf(maxBytes, info.maxBytes - bytes)
                if (room <= 0) throw IllegalStateException("DATA_LIMIT_EXCEEDED")
                onRequest()
                val reply = raw.send(url, body, timeoutSeconds.coerceIn(1, 15), room)
                bytes += reply.body.size; onBytes(reply.body.size)
                if (reply.body.size > room) throw IllegalStateException("DATA_LIMIT_EXCEEDED")
                if (reply.status in 300..399) throw IllegalStateException("HTTP_REDIRECT_REJECTED:${reply.status}")
                if ((reply.status != 429 && reply.status != 503) || attempt >= info.retryDelaysMillis.size) return reply
                pause(info.retryDelaysMillis[attempt++])
            }
        }
        private fun allowed(url: String) = runCatching {
            val u = URI(url)
            u.scheme == "https" && u.host in info.hosts && u.rawUserInfo == null && u.port == -1 && u.rawFragment == null && url.length <= 2_048
        }.getOrDefault(false)
    }

    private class GuardedStorage(private val inner: PartStorage) : PartStorage {
        override fun read(key: String): String? { check(key); return inner.read(key) }
        override fun write(key: String, text: String) { check(key); require(text.length <= 1_000_000) { "PART_STORAGE_LIMIT" }; inner.write(key, text) }
        private fun check(key: String) = require(key.matches(Regex("[a-z][a-z0-9-]{0,31}"))) { "PART_STORAGE_KEY_INVALID" }
    }
}

/** Plain HTTPS without redirects. The deadline covers the whole request, including slow or blocked servers. */
class UrlHttp : RawHttp {
    private val open = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    override fun cancel() { open.forEach { c -> runCatching { c.disconnect() } } }

    override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long): HttpReply {
        require(url.startsWith("https://")) { "HTTPS_URL_REQUIRED" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false; c.useCaches = false
        c.connectTimeout = (timeoutSeconds * 1_000).toInt(); c.readTimeout = c.connectTimeout
        c.setRequestProperty("Accept", "application/json, text/plain"); c.setRequestProperty("User-Agent", "PublicPhoneVerifier/2")
        open += c
        val deadline = DEADLINES.schedule({ c.disconnect() }, timeoutSeconds, TimeUnit.SECONDS)
        try {
            if (jsonBody != null) {
                c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            if (status in 300..399) return HttpReply(status, ByteArray(0))
            val stream = (if (status in 200..299) c.inputStream else c.errorStream) ?: return HttpReply(status, ByteArray(0))
            // Error pages are never evidence; read little of them.
            val limit = if (status in 200..299) maxBytes else minOf(maxBytes, 4_096)
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8_192)
            stream.use { while (true) {
                val n = it.read(buffer); if (n < 0) break
                if (out.size() + n > limit) { if (status in 200..299) throw IllegalStateException("HTTP_RESPONSE_TOO_LARGE"); break }
                out.write(buffer, 0, n)
            } }
            return HttpReply(status, out.toByteArray())
        } finally { deadline.cancel(false); open -= c; c.disconnect() }
    }
    private companion object {
        val DEADLINES = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "part-http-deadline").apply { isDaemon = true } }
    }
}
