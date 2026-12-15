package testkit

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Deliberately bad parts. The host and the exam must stop every one of them. */
class PartHostTest {
    private val info = PartInfo("demo-part", "demo", PartKind.INDUSTRY, 1, "demo:1", setOf("good.example.com"), 1_000, 5, emptyList())
    private class Proof(val point: FinalizedPoint, override val domain: String) : FinalityEvidence { override val sourceSetHash = "s" }
    /** An engine run whose verifier accepts everything, as a careless author might write. */
    private fun careless(c: PartContext, point: FinalizedPoint, domain: String = info.domain, part: PartInfo? = info): VerificationResult {
        val adapter = object : ChainAdapter {
            override val adapterId = "x"; override fun latestFinalized() = point
            override fun fetchEvidence(point: FinalizedPoint) = EvidenceFetch(Proof(point, domain), DataUsage(0, 1), emptyList(), emptyList())
            override fun refreshTrust(current: TrustSnapshot) = current; override fun dataUsage() = DataUsage(0, 1)
        }
        val yes = object : EvidenceVerifier {
            override fun supports(evidence: FinalityEvidence) = true
            override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier) = EvidenceAssessment(point, "d", 1, 1)
        }
        return VerificationEngine(c.signatures, 1_000, listOf(yes), part).verify(adapter, TrustSnapshot(0, emptyList(), chainIdentifier = domain))
    }
    private fun host(storage: PartStorage = MemoryStorage(), reply: (String) -> HttpReply = { HttpReply(200, "5 ab".toByteArray()) }) =
        PartHost(object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) = reply(url) }, { storage }, JvmEd25519Verifier(), pause = {})
    private fun part(body: (PartContext) -> VerificationResult) = object : VerificationPart { override val info = this@PartHostTest.info; override fun check(context: PartContext) = PartOutcome(body(context), mapOf("state" to "x")) }
    private fun reason(last: FinalizedPoint? = null, body: (PartContext) -> VerificationResult) = host().run(part(body), last).result.also { assertNull(it.record) }.reasons.single()
    private val five = FinalizedPoint(5, "ab")

    @Test fun honestResultPassesAndNamesItsPart() {
        val r = host().run(part { careless(it, five) }, FinalizedPoint(4, "cd")).result
        assertEquals(ResultStatus.VERIFIED, r.status); assertEquals("demo-part", r.record!!.adapterName)
        assertTrue(r.record!!.canonicalBytes().toString(Charsets.UTF_8).endsWith("\nindustry\n1"))
    }

    @Test fun forgedRecordsAndBorrowedNamesAreRefused() {
        val real = host().run(part { careless(it, five) }, null).result.record!!
        val fake = object : AttestationRecord by real { override val slot = 99L }
        assertEquals("PART_RECORD_NOT_FROM_ENGINE", reason { VerificationResult(ResultStatus.VERIFIED, emptyList(), fake) })
        assertEquals("PART_RECORD_NOT_FROM_ENGINE", reason { VerificationResult(ResultStatus.VERIFIED, emptyList(), null) })
        assertEquals("PART_RECORD_IDENTITY_MISMATCH", reason { careless(it, five, domain = "bitcoin-mainnet") })
        assertEquals("PART_RECORD_IDENTITY_MISMATCH", reason { careless(it, five, part = info.copy(id = "bitcoin-pow")) })
        assertEquals("PART_RECORD_IDENTITY_MISMATCH", reason { careless(it, five, part = null) })
    }

    @Test fun positionNeverGoesBack() {
        assertEquals("CHECKPOINT_ROLLBACK", reason(FinalizedPoint(6, "ab")) { careless(it, five) })
        assertEquals("SAME_POSITION_CONTENT_MISMATCH", reason(FinalizedPoint(5, "cd")) { careless(it, five) })
        assertEquals(NO_NEW_RECORD, reason(five) { careless(it, five) })
    }

    @Test fun forbiddenAddressesStopThePartEvenIfItHidesTheError() {
        listOf("https://evil.example.com/", "http://good.example.com/", "https://good.example.com:8443/", "https://u:p@good.example.com/", "https://good.example.com.evil.com/",
            "https://127.0.0.1/", "file:///etc/passwd", "https://GOOD.example.com@evil.com/", "not a url").forEach { url ->
            assertEquals("PART_BROKE_NETWORK_RULE_MISMATCH", reason { c -> runCatching { c.http.get(url) }; careless(c, five) }, url)
        }
        assertEquals("PART_BROKE_NETWORK_RULE_MISMATCH", reason { c -> runCatching { c.http.post("https://good.example.com/", "x".repeat(5_000)) }; careless(c, five) })
    }

    @Test fun crashesLoopsAndGreedStayInsideThePart() {
        fun dive(n: Int): Int = if (n < 0) 0 else dive(n + 1) + 1
        assertEquals("PART_CRASHED:STACK", reason { dive(0); careless(it, five) })
        assertEquals("REQUEST_LIMIT_REACHED", reason { c -> while (true) c.http.get("https://good.example.com/"); @Suppress("UNREACHABLE_CODE") careless(c, five) })
        val big = host { HttpReply(200, ByteArray(1_001)) }.run(part { c -> c.http.get("https://good.example.com/"); careless(c, five) }, null)
        assertEquals(listOf("DATA_LIMIT_EXCEEDED"), big.result.reasons)
        assertEquals("PART_STORAGE_KEY_INVALID", reason { it.storage.read("../other"); careless(it, five) })
        assertEquals("PART_STORAGE_LIMIT", reason { it.storage.write("a", "x".repeat(1_000_001)); careless(it, five) })
    }

    @Test fun stateIsWrittenOnlyOnCommitAndNotAfterRefusal() {
        val storage = MemoryStorage(); val h = host(storage); val p = part { careless(it, five) }
        val ok = h.run(p, null); assertNull(storage.read("state")); h.commit(p, ok); assertEquals("x", storage.read("state"))
        assertTrue(h.run(p, FinalizedPoint(9, "zz")).afterSaved.isEmpty())
    }

    @Test fun cancelledRunNeverProducesARecord() {
        val h = host(); assertEquals(listOf("CANCELLED"), h.run(part { c -> h.cancel(); careless(c, five) }, null).result.reasons)
    }

    @Test fun invalidDeclarationsAreRefused() {
        listOf<() -> PartInfo>({ info.copy(id = "Bad Id") }, { info.copy(domain = "a\nb") }, { info.copy(hosts = setOf("localhost")) }, { info.copy(hosts = setOf("10.0.0.1")) },
            { info.copy(hosts = setOf("*.example.com")) }, { info.copy(maxBytes = 5_000_000) }, { info.copy(version = 0) }).forEach { make ->
            assertThrows(IllegalArgumentException::class.java) { make() }
        }
    }

    @Test fun examFailsAPartThatBelievesAnything() {
        val gullible = { part { c -> c.http.get("https://good.example.com/x").body.toString(Charsets.UTF_8).split(' ').let { careless(c, FinalizedPoint(it[0].toLong(), it[1])) } } }
        assertThrows(AssertionError::class.java) { PartContract.check(PartFixture(gullible, { _, _ -> "5 ab".toByteArray() }, five, 0)) }
    }
}
