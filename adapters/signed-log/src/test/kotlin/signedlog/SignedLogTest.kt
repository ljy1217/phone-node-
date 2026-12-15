package signedlog

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import testkit.PartContract
import testkit.PartFixture

class SignedLogTest {
    private val config = SignedLogSample.config
    private val server = SignedLogSample.Server()
    private fun reply(url: String) = server.send(url, null, 1, 1).body
    private val head = reply("https://copy-a.example.com/log/head").toString(Charsets.UTF_8).split(' ').let { FinalizedPoint(it[0].toLong(), it[1]) }
    private val now = 1_797_320_000_000L
    private fun run(c: SignedLogConfig, last: FinalizedPoint? = null, now: Long = this.now, raw: RawHttp = server) =
        PartHost(raw, { MemoryStorage() }, JvmEd25519Verifier(), nowMillis = { now }, pause = {}).run(SignedLogPart(c), last).result

    @Test fun passesTheCommonPartExam() = PartContract.check(PartFixture({ SignedLogPart(config) }, { url, _ -> reply(url) }, head, now, mutations = 400))

    @Test fun continuesFromTheLastVerifiedLineInSmallSteps() {
        val first = run(config.copy(maxEntriesPerRun = 5)); assertEquals(5L, first.record!!.slot)
        val second = run(config.copy(maxEntriesPerRun = 5), FinalizedPoint(5, first.record!!.blockHash)); assertEquals(10L, second.record!!.slot)
        assertEquals("industry", second.record!!.partKind)
        assertNotEquals(ResultStatus.VERIFIED, run(config, FinalizedPoint(5, "12".repeat(32))).status)
    }

    @Test fun unknownRevokedAndFutureDevicesAreRefused() {
        assertTrue(run(config.copy(devices = config.devices.take(1))).reasons[0].startsWith("LOG_DEVICE_NOT_ALLOWED"))
        assertTrue(run(config.copy(devices = config.devices.map { it.copy(lastSequence = 7) })).reasons[0].startsWith("LOG_DEVICE_NOT_ALLOWED"))
        val swapped = config.devices.let { d -> listOf(d[0].copy(publicKey = d[1].publicKey), d[1].copy(publicKey = d[0].publicKey)) }
        assertTrue(run(config.copy(devices = swapped)).reasons[0].startsWith("LOG_SIGNATURE_MISMATCH"))
        assertTrue(run(config, now = 1_797_300_000_000L).reasons[0].startsWith("LOG_TIME_MISMATCH"))
        assertNotEquals(ResultStatus.VERIFIED, run(config.copy(logId = "other-site")).status)
    }

    @Test fun bothCopiesCheatingTogetherStillFailOnTheDeviceSignature() {
        // The head is recomputed to fit the forged last line, so only the signature can reveal it.
        val lines = reply("https://copy-a.example.com/log/entries?after=0&count=12").toString(Charsets.UTF_8).lines()
        val forged = lines.dropLast(1) + lines.last().split('|').toMutableList().also { it[4] = "ee".repeat(32) }.joinToString("|")
        val hash = LogEntry.parse(forged.last()).hash("sample-site")
        val r = run(config, raw = SignedLogSample.Server { url, _ -> if (url.endsWith("/head")) "12 $hash" else forged.joinToString("\n") })
        assertEquals(listOf("LOG_SIGNATURE_MISMATCH:12"), r.reasons)
    }

    @Test fun bundledSampleReportsAllAttacksRefused() {
        val report = SignedLogSample.run(JvmEd25519Verifier())
        assertEquals(12L, report.verifiedLines); assertTrue(report.passed)
    }
}
