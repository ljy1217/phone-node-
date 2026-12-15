package testkit

import core.*
import java.util.Random

/**
 * The exam every part has to pass before it may be plugged in. The part author supplies recorded replies;
 * the exam then replays them honestly and under attack.
 */
class PartFixture(
    val part: () -> VerificationPart,
    /** Recorded reply for a URL (and POST body), or null when the recording has none. */
    val reply: (url: String, body: String?) -> ByteArray?,
    val expected: FinalizedPoint,
    val nowMillis: Long,
    val lastVerified: FinalizedPoint? = null,
    val signatures: SignatureVerifier = JvmEd25519Verifier(),
    /** Single-bit and structural changes tried on recorded replies. */
    val mutations: Int = 60,
    val storage: () -> PartStorage = { MemoryStorage() }
)

object PartContract {
    fun check(f: PartFixture) {
        val asked = LinkedHashSet<Pair<String, String?>>()
        val honest = { url: String, body: String? -> asked += url to body; f.reply(url, body)?.let { HttpReply(200, it) } ?: HttpReply(404, ByteArray(0)) }
        val info = f.part().info

        val good = run(f, honest)
        expect(good.result.status == ResultStatus.VERIFIED, "honest replies must verify: ${good.result.reasons}")
        val record = good.result.record!!
        expect(FinalizedPoint(record.slot, record.blockHash) == f.expected, "wrong result: ${record.slot} ${record.blockHash}")
        expect(record.recordFormatVersion == 2 && record.partKind == info.kind.name.lowercase() && record.adapterName == info.id, "record does not name its part")

        // Position rules, enforced whatever the part itself does.
        refused(f, "repeat", honest, f.expected)
        refused(f, "rollback", honest, FinalizedPoint(f.expected.height + 1, f.expected.blockHash))
        refused(f, "other content at the same position", honest, FinalizedPoint(f.expected.height, "ab".repeat(32)))

        // Broken networks.
        asked.map { java.net.URI(it.first).host }.distinct().forEach { host ->
            safe(f, "server down: $host", { u, b -> if (u.contains(host)) HttpReply(500, ByteArray(0)) else honest(u, b) })
            safe(f, "server throws: $host", { u, b -> if (u.contains(host)) throw java.io.IOException("down") else honest(u, b) })
        }
        listOf("", "null", "{}", "[]", "<html>", "[".repeat(200_000), "{\"a\":".repeat(100_000), "9".repeat(50_000), "\u0000\uffff").forEach { junk ->
            refused(f, "junk reply ${junk.take(6)}", { _, _ -> HttpReply(200, junk.toByteArray()) }, f.lastVerified)
        }
        refused(f, "redirect", { _, _ -> HttpReply(302, ByteArray(0)) }, f.lastVerified)
        refused(f, "endless 429", { _, _ -> HttpReply(429, ByteArray(0)) }, f.lastVerified)
        refused(f, "oversized", { _, _ -> HttpReply(200, ByteArray(info.maxBytes.toInt() + 1)) }, f.lastVerified)

        // Lies: each recorded reply is damaged in turn. A harmless change may pass, but only with the same true result.
        val random = Random(20261215)
        val urls = asked.toList()
        repeat(f.mutations) { n ->
            val target = urls[n % urls.size]
            val original = f.reply(target.first, target.second) ?: return@repeat
            if (original.isEmpty()) return@repeat
            val changed = when (n / urls.size % 4) {
                0 -> original.copyOf().also { b -> val i = random.nextInt(b.size); b[i] = (b[i].toInt() xor (1 shl random.nextInt(3))).toByte() }
                1 -> original.copyOf(original.size * (1 + random.nextInt(9)) / 10)
                2 -> digitChanged(original, random)
                else -> { val i = random.nextInt(original.size); val j = (i + 1 + random.nextInt(200)).coerceAtMost(original.size); original.copyOfRange(0, i) + original.copyOfRange(j, original.size) }
            }
            safe(f, "damaged reply #$n ${target.first}", { u, b -> if (u to b == target) HttpReply(200, changed) else honest(u, b) })
        }
    }

    private fun digitChanged(original: ByteArray, random: Random): ByteArray {
        val digits = original.indices.filter { original[it] in '0'.code.toByte()..'9'.code.toByte() }
        if (digits.isEmpty()) return original
        return original.copyOf().also { val i = digits[random.nextInt(digits.size)]; it[i] = ('0'.code + (it[i] - '0'.code + 1 + random.nextInt(8)) % 10).toByte() }
    }

    private fun run(f: PartFixture, server: (String, String?) -> HttpReply, last: FinalizedPoint? = f.lastVerified): PartOutcome {
        val raw = object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) = server(url, jsonBody) }
        return PartHost(raw, { f.storage() }, f.signatures, nowMillis = { f.nowMillis }, pause = {}).run(f.part(), last)
    }
    private fun refused(f: PartFixture, name: String, server: (String, String?) -> HttpReply, last: FinalizedPoint?) {
        val r = run(f, server, last).result
        expect(r.status != ResultStatus.VERIFIED && r.record == null && r.reasons.isNotEmpty(), "$name must be refused")
    }
    private fun safe(f: PartFixture, name: String, server: (String, String?) -> HttpReply) {
        val record = run(f, server).result.record ?: return
        expect(FinalizedPoint(record.slot, record.blockHash) == f.expected, "$name produced a false record: ${record.slot} ${record.blockHash}")
    }
    private fun expect(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
