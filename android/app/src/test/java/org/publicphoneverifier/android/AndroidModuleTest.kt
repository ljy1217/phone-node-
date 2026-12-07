package org.publicphoneverifier.android

import android.content.Context
import core.AttestationRecord
import core.JvmEd25519Verifier
import core.ResultStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AndroidModuleTest {
    @Test fun workPolicyEnforcesChargingUnmeteredAndBatteryThreshold() {
        assertTrue(RunPolicy.mayRun(true, true, false))
        assertFalse(RunPolicy.mayRun(false, true, false))
        assertFalse(RunPolicy.mayRun(true, false, false))
        assertFalse(RunPolicy.mayRun(true, true, true))
        assertFalse(RunPolicy.mustStop(399, true))
        assertTrue(RunPolicy.mustStop(400, true))
        assertTrue(RunPolicy.mustStop(250, false))
    }

    @Test fun runDeadlineIsExactlyFiveMinutes() {
        assertFalse(RunPolicy.timeLimitReached(1_000, 300_999))
        assertTrue(RunPolicy.timeLimitReached(1_000, 301_000))
    }

    @Test fun storedSlotsMustStrictlyAdvanceAndRejectDuplicates() {
        SlotGuard.requireAdvance(null, 10)
        SlotGuard.requireAdvance(10, 11)
        assertFailsWithMessage("DUPLICATE_SLOT") { SlotGuard.requireAdvance(10, 10) }
        assertFailsWithMessage("SLOT_ROLLBACK") { SlotGuard.requireAdvance(11, 10) }
    }

    @Test fun atomicStoreAcceptsVerifiedRecordAndRejectsDuplicateAndRollback() {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = RecordStore(context) { _, _ -> true }
        val first = fakeRecord(55)
        store.save(first, byteArrayOf(1, 2), "TEE", 100)
        assertEquals(55L, store.read()!!.slot)
        assertFailsWithMessage("DUPLICATE_SLOT") { store.save(fakeRecord(55), byteArrayOf(1), "TEE", 101) }
        assertFailsWithMessage("SLOT_ROLLBACK") { store.save(fakeRecord(54), byteArrayOf(1), "TEE", 102) }
    }

    @Test fun signingApiHasNoRawByteOrExternalInputOverload() {
        val methods = DeviceSigner::class.java.declaredMethods.filter { it.name == "signRecord" }
        assertEquals(1, methods.size)
        assertArrayEquals(arrayOf(AttestationRecord::class.java), methods.single().parameterTypes)
    }

    @Test fun androidVerifierMatchesJvmVerifierOnN2RealCapturedTransactions() {
        val base = sequenceOf(System.getenv("N2_BASE_DIR"), System.getProperty("n2.baseDir"), "../..", "../../N2-1", "../../N2-1-2", "../../N2-1-원본")
            .filterNotNull().map(::File).firstOrNull { it.resolve("test-vectors/real").isDirectory }
            ?: error("N2_TEST_VECTORS_NOT_FOUND: provide N2_BASE_DIR pointing to unchanged N2-1")
        val fixtures = base.resolve("test-vectors/real").listFiles { f -> f.extension == "json" && f.name.startsWith("vote-") }!!.sortedBy { it.name }
        assertTrue("expected at least 20 captured N2-1 vectors", fixtures.size >= 20)
        val android = AndroidEd25519Verifier()
        val jvm = JvmEd25519Verifier()
        var checked = 0
        fixtures.forEach { f ->
            val json = org.json.JSONObject(f.readText())
            val tx = android.util.Base64.decode(json.getString("rawTransactionBase64"), android.util.Base64.DEFAULT)
            val parsed = parseSignatures(tx)
            assertTrue("${f.name}: no signatures parsed", parsed.isNotEmpty())
            parsed.forEach { (pub, message, signature) ->
                val a = android.verify("Ed25519", pub, message, signature)
                val b = jvm.verify("Ed25519", pub, message, signature)
                assertEquals("${f.name}: Ed25519 result differs", b, a)
                assertTrue("${f.name}: captured signature must verify", a)
                checked++
            }
        }
        assertTrue("no signatures exercised", checked > 0)
    }

    private fun parseSignatures(tx: ByteArray): List<Triple<ByteArray, ByteArray, ByteArray>> {
        var p = 0
        val (count, next) = shortVec(tx, p); p = next
        require(count in 1..64 && p + 64 * count < tx.size)
        val signatures = List(count) { tx.copyOfRange(p + 64 * it, p + 64 * (it + 1)) }
        p += 64 * count
        val messageStart = p
        val first = tx[p++].toInt() and 255
        require(first and 128 == 0) { "VERSIONED_TX_UNSUPPORTED_IN_FIXTURE" }
        val required = first
        p += 2
        val (keysCount, keyNext) = shortVec(tx, p); p = keyNext
        val keys = List(keysCount) { tx.copyOfRange(p + it * 32, p + (it + 1) * 32) }
        p += keysCount * 32 + 32
        return (0 until minOf(required, signatures.size)).map { i ->
            Triple(keys[i], tx.copyOfRange(messageStart, tx.size), signatures[i])
        }
    }

    private fun shortVec(bytes: ByteArray, start: Int): Pair<Int, Int> {
        var p = start; var value = 0; var shift = 0
        while (true) {
            require(p < bytes.size && shift <= 21)
            val b = bytes[p++].toInt() and 255
            value = value or ((b and 127) shl shift)
            if (b and 128 == 0) return value to p
            shift += 7
        }
    }

    private fun fakeRecord(slot: Long) = object : AttestationRecord {
        override val slot = slot
        override val blockHash = "hash-$slot"
        override val voteSignaturesHash = "votes"
        override val stakeNumerator = 2L
        override val stakeDenominator = 3L
        override val rpcListHash = "rpcs"
        override val status = ResultStatus.VERIFIED
        override val recordFormatVersion = 1
        override val chainIdentifier = "chain"
        override val adapterName = "test"
        override val trustEpoch = 1L
        override val trustSnapshotHash = "snapshot"
        override val blockHashSource = "test"
        override fun canonicalBytes() = "$slot\nhash-$slot\nvotes\n2/3\nrpcs\nverified\n1\nchain\ntest\n1\nsnapshot\ntest".toByteArray()
    }

    private fun assertFailsWithMessage(expected: String, block: () -> Unit) {
        try { block(); fail("expected $expected") } catch (e: IllegalArgumentException) { assertEquals(expected, e.message) }
    }
}
