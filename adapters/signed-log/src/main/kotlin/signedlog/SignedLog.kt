package signedlog

import core.*
import java.net.URI
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * One line of a device history: which device recorded what, when, linked to the line before it.
 * Only the hash of the content is published, so the content itself can stay private.
 */
data class LogEntry(val sequence: Long, val device: String, val timeMillis: Long, val subject: String,
                    val contentHash: String, val previousHash: String, val signature: ByteArray) {
    init {
        require(sequence > 0 && timeMillis >= 0 && device.matches(NAME) && subject.matches(NAME)) { "LOG_ENTRY_INVALID" }
        require(contentHash.matches(HASH) && previousHash.matches(HASH) && signature.size in 60..80) { "LOG_ENTRY_INVALID" }
    }
    fun message(logId: String): ByteArray =
        "PONDLOG1\n$logId\n$sequence\n$device\n$timeMillis\n$subject\n$contentHash\n$previousHash".toByteArray(Charsets.UTF_8)
    fun hash(logId: String): String = sha256(message(logId))

    companion object {
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
        internal val HASH = Regex("[0-9a-f]{64}")
        fun parse(line: String): LogEntry {
            val f = line.split('|')
            require(f.size == 7) { "LOG_LINE_INVALID" }
            return LogEntry(f[0].toLongOrNull() ?: 0, f[1], f[2].toLongOrNull() ?: -1, f[3], f[4], f[5], decodeHex(f[6]))
        }
    }
}

/** A device allowed to write. Key: 32-byte Ed25519 or 65-byte P-256 point, as common security chips export them. */
data class LogDevice(val id: String, val publicKey: String, /** Last line accepted from it; later lines are refused. */ val lastSequence: Long = Long.MAX_VALUE) {
    init { require(publicKey.matches(Regex("[0-9a-f]{64}|04[0-9a-f]{128}"))) { "LOG_DEVICE_KEY_INVALID" } }
}

class SignedLogEvidence(val checkpoint: FinalizedPoint, val entries: List<LogEntry>, override val sourceSetHash: String, override val domain: String) : FinalityEvidence

data class SignedLogConfig(val logId: String, val name: String, val sources: List<String>, val devices: List<LogDevice>, val start: FinalizedPoint, val maxEntriesPerRun: Int = 500) {
    init {
        require(logId.matches(Regex("[a-z0-9][a-z0-9-]{1,39}")) && devices.isNotEmpty() && devices.map { it.id }.distinct().size == devices.size) { "LOG_CONFIG_INVALID" }
        require(sources.size in 2..4 && sources.map { URI(it).host }.distinct().size == sources.size) { "TWO_INDEPENDENT_COPIES_REQUIRED" }
        require(start.height >= 0 && start.blockHash.matches(LogEntry.HASH) && maxEntriesPerRun in 1..1_000) { "LOG_CONFIG_INVALID" }
    }
}

/**
 * Sample industry part. The same history is kept in at least two places:
 *   GET <source>/head                      -> "<sequence> <hash>"
 *   GET <source>/entries?after=N&count=M   -> one line per entry, fields separated by "|"
 * It proves that nothing recorded was changed, removed or reordered. It cannot prove that a device measured correctly.
 */
class SignedLogPart(private val config: SignedLogConfig) : VerificationPart {
    override val info = PartInfo("signed-log-${config.logId}".take(40), config.name, PartKind.INDUSTRY, 1, "log:${config.logId}",
        config.sources.map { URI(it).host.lowercase() }.toSet(), 1_000_000, 40)

    override fun check(context: PartContext): PartOutcome {
        val from = context.lastVerified?.takeIf { it.height > config.start.height } ?: config.start
        val adapter = Adapter(context, from)
        val devices = config.devices.sortedBy { it.id }.map { TrustMember(it.id, it.publicKey, 1) }
        val trust = TrustSnapshot(0, devices, from, info.domain)
        val verifier = SignedLogVerifier(config, context.nowMillis)
        return PartOutcome(VerificationEngine(context.signatures, info.maxBytes, listOf(verifier), info).verify(adapter, trust))
    }

    private inner class Adapter(private val context: PartContext, private val from: FinalizedPoint) : ChainAdapter {
        override val adapterId = info.id
        private var bytes = 0L
        private fun text(url: String): String {
            val r = context.http.get(url); bytes += r.body.size
            check(r.status == 200) { "HTTP_STATUS:${r.status}" }
            return r.body.toString(Charsets.UTF_8).trim()
        }
        private fun head(source: String): FinalizedPoint = text("$source/head").split(' ').let {
            require(it.size == 2 && it[1].matches(LogEntry.HASH)) { "LOG_HEAD_INVALID" }
            FinalizedPoint(it[0].toLongOrNull() ?: -1, it[1])
        }
        private val entries = ArrayList<LogEntry>()

        /** The shortest copy sets the target, so a copy that is a little behind does not stop the check. */
        override fun latestFinalized(): FinalizedPoint {
            val heads = config.sources.map(::head)
            val target = minOf(heads.minOf { it.height }, from.height + config.maxEntriesPerRun)
            if (target < from.height) throw EvidenceMismatchException("CHECKPOINT_ROLLBACK")
            val expected = heads.filter { it.height == target }.map { it.blockHash }
            if (target == from.height) {
                if (expected.any { it != from.blockHash }) throw EvidenceMismatchException("LOG_HISTORY_MISMATCH")
                error(NO_NEW_RECORD)
            }
            val copies = config.sources.map { s -> text("$s/entries?after=${from.height}&count=${target - from.height}").lines().map(LogEntry::parse) }
            if (copies.any { it.size.toLong() != target - from.height }) throw EvidenceMismatchException("LOG_LENGTH_MISMATCH")
            val hashes = copies.map { it.last().hash(config.logId) }.distinct()
            if (hashes.size != 1 || expected.any { it != hashes[0] }) throw EvidenceMismatchException("LOG_COPIES_MISMATCH")
            entries += copies[0]
            return FinalizedPoint(target, hashes[0])
        }
        override fun fetchEvidence(point: FinalizedPoint) = EvidenceFetch(
            SignedLogEvidence(point, entries, sha256(config.sources.sorted().joinToString("\n")), info.domain), dataUsage(), emptyList(), config.sources.map { sha256(it) })
        override fun refreshTrust(current: TrustSnapshot) = current
        override fun dataUsage() = DataUsage(bytes, info.maxBytes)
    }
}

class SignedLogVerifier(private val config: SignedLogConfig, private val nowMillis: () -> Long) : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence) = evidence is SignedLogEvidence

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is SignedLogEvidence)
        fun need(ok: Boolean, reason: String) { if (!ok) throw EvidenceMismatchException(reason) }
        val devices = config.devices.associateBy { it.id }
        need(trust.members.associate { it.subject to it.authorityKeyHex } == devices.mapValues { it.value.publicKey }, "LOG_DEVICE_LIST_MISMATCH")
        var previous = requireNotNull(trust.checkpoint) { "LOG_START_REQUIRED" }
        var time = 0L
        need(evidence.entries.isNotEmpty(), "LOG_LENGTH_MISMATCH")
        evidence.entries.forEach { e ->
            val at = e.sequence
            need(at == previous.height + 1 && e.previousHash == previous.blockHash, "LOG_LINK_MISMATCH:$at")
            need(e.timeMillis >= time && e.timeMillis <= nowMillis() + 600_000, "LOG_TIME_MISMATCH:$at")
            val device = devices[e.device]
            need(device != null && at <= device.lastSequence, "LOG_DEVICE_NOT_ALLOWED_MISMATCH:$at")
            need(validSignature(device!!.publicKey, e.message(config.logId), e.signature, signatures), "LOG_SIGNATURE_MISMATCH:$at")
            time = e.timeMillis
            previous = FinalizedPoint(at, e.hash(config.logId))
        }
        need(previous == evidence.checkpoint, "LOG_HEAD_MISMATCH")
        val digest = sha256(evidence.entries.joinToString("\n") { it.hash(config.logId) + encodeHex(it.signature) })
        val count = evidence.entries.size.toLong()
        return EvidenceAssessment(previous, digest, count, count, 1, 1)
    }

    private fun validSignature(key: String, message: ByteArray, signature: ByteArray, ed25519: SignatureVerifier): Boolean {
        if (key.length == 64) return ed25519.verify("Ed25519", decodeHex(key), message, signature)
        return runCatching {
            val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodeHex(P256_PREFIX + key)))
            Signature.getInstance("SHA256withECDSA").run { initVerify(public); update(message); verify(signature) }
        }.getOrDefault(false)
    }
    private companion object { const val P256_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d030107034200" }
}

/** A made-up history bundled with the app to show that the plug works. It is not data from a real site. */
object SignedLogSample {
    private const val RESOURCE = "/signedlog/sample.txt"
    private val lines by lazy { SignedLogSample::class.java.getResourceAsStream(RESOURCE)!!.use { it.readBytes() }.toString(Charsets.UTF_8).trim().lines() }
    private val entries get() = lines.filterNot { it.startsWith("#") }
    private val sources = listOf("https://copy-a.example.com/log", "https://copy-b.example.com/log")
    val config by lazy {
        SignedLogConfig("sample-site", "기기 기록 견본", sources,
            lines.filter { it.startsWith("#device ") }.map { it.split(' ').let { f -> LogDevice(f[1], f[2]) } }, FinalizedPoint(0, "0".repeat(64)))
    }

    /** Answers like two servers would, without any network. change may alter a reply to try an attack. */
    class Server(private val change: (String, String) -> String = { _, body -> body }) : RawHttp {
        override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long): HttpReply {
            val body = if (url.endsWith("/head")) entries.last().let { LogEntry.parse(it).run { "$sequence ${hash("sample-site")}" } }
                else Regex("after=(\\d+)&count=(\\d+)").find(url)!!.groupValues.let { g -> entries.drop(g[1].toInt()).take(g[2].toInt()).joinToString("\n") }
            return HttpReply(200, change(url, body).toByteArray())
        }
    }

    data class Report(val verifiedLines: Long, val attacksTried: Int, val attacksRefused: Int) { val passed get() = verifiedLines > 0 && attacksTried == attacksRefused }

    /** Verifies the sample, then tries to slip changed copies past the same code. */
    fun run(signatures: SignatureVerifier): Report {
        fun check(change: (String, String) -> String) = PartHost(Server(change), { MemoryStorage() }, signatures, pause = {}).run(SignedLogPart(config), null).result
        val good = check { _, b -> b }
        fun onEntries(edit: (List<String>) -> List<String>): (String, String) -> String = { url, b -> if (url.contains("/entries")) edit(b.lines()).joinToString("\n") else b }
        val attacks = listOf<(String, String) -> String>(
            onEntries { l -> l.mapIndexed { i, s -> if (i == 4) s.replaceFirst("temperature", "temperaturE") else s } },
            onEntries { l -> l.filterIndexed { i, _ -> i != 3 } },
            onEntries { l -> l.toMutableList().apply { add(2, removeAt(5)) } },
            { url, b -> if (url.contains("copy-b") && url.endsWith("/head")) b.substringBefore(' ') + " " + "f".repeat(64) else b }
        )
        return Report(good.record?.slot ?: 0, attacks.size, attacks.count { check(it).status != ResultStatus.VERIFIED })
    }
}
