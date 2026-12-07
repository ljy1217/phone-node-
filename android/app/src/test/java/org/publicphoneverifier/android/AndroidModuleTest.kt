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
        try {
            val first = fakeRecord(55)
            store.save(first, byteArrayOf(1, 2), "TEE", 100)
            assertEquals(55L, store.read()!!.slot)
            assertFailsWithMessage("DUPLICATE_SLOT") { store.save(fakeRecord(55), byteArrayOf(1), "TEE", 101) }
            assertFailsWithMessage("SLOT_ROLLBACK") { store.save(fakeRecord(54), byteArrayOf(1), "TEE", 102) }
        } finally {
            File(context.filesDir, "attestation-v1.json").delete()
            File(context.filesDir, "attestation-v1.json.bak").delete()
        }
    }

    @Test fun signingApiHasNoRawByteOrExternalInputOverload() {
        val methods = DeviceSigner::class.java.declaredMethods.filter { it.name == "signRecord" }
        assertEquals(1, methods.size)
        assertArrayEquals(arrayOf(AttestationRecord::class.java), methods.single().parameterTypes)
    }

    @Test fun bitcoinIsTheDefaultAndChainChoicePersists() {
        val context: Context = RuntimeEnvironment.getApplication()
        assertEquals(ChainChoice.BITCOIN, NodePreferences.chain(context))
        NodePreferences.saveChain(context, ChainChoice.SOLANA_COMPAT)
        assertEquals(ChainChoice.SOLANA_COMPAT, NodePreferences.chain(context))
        NodePreferences.saveChain(context, ChainChoice.BITCOIN)
        assertEquals(ChainChoice.BITCOIN, NodePreferences.chain(context))
    }

    @Test fun bitcoinSettingsAndEditableHttpsSourcesPersist() {
        val context: Context = RuntimeEnvironment.getApplication()
        val before = NodePreferences.bitcoin(context)
        NodePreferences.saveBitcoin(context, "https://example.org/api", "https://example.net/api",
            (before.checkpoint.height + 1).toString(), "a".repeat(64))
        val after = NodePreferences.bitcoin(context)
        assertEquals(listOf("https://example.org/api", "https://example.net/api"), after.sources)
        assertEquals(before.checkpoint.height + 1, after.checkpoint.height)
        assertEquals("a".repeat(64), after.checkpoint.hash)
    }

    @Test fun checkpointStorageAllowsForwardOnlyAndRejectsRollback() {
        val store = CheckpointStore(RuntimeEnvironment.getApplication())
        val first = store.getOrCreateDefault()
        store.saveUserCheckpoint(first.height + 1, "1".repeat(64))
        assertEquals(first.height + 1, store.read().height)
        assertFailsWithMessage("CHECKPOINT_ROLLBACK") { store.saveUserCheckpoint(first.height, first.hash) }
        assertFailsWithMessage("CHECKPOINT_HASH_CONFLICT") { store.saveUserCheckpoint(first.height + 1, "2".repeat(64)) }
    }

    @Test fun automaticCheckpointAdvanceRequiresVerifiedBitcoinRecord() {
        val context: Context = RuntimeEnvironment.getApplication()
        val recordFile = File(context.filesDir, "attestation-v1.json")
        val checkpointFile = File(context.filesDir, "bitcoin-checkpoint-v1.json")
        recordFile.delete(); File(context.filesDir, "attestation-v1.json.bak").delete(); checkpointFile.delete()
        val testRecordStore = RecordStore(context) { _, _ -> true }
        val store = CheckpointStore(context) { null }
        val anchor = store.getOrCreateDefault()
        val verified = fakeRecord(anchor.height + 1, chainId = "bitcoin-mainnet", hash = "b".repeat(64))
        store.advanceAfterVerified(verified)
        assertEquals(anchor.height + 1, store.read().height)
        assertEquals("b".repeat(64), store.read().hash)
        assertFailsWithMessage("BITCOIN_VERIFIED_RECORD_REQUIRED") {
            store.advanceAfterVerified(fakeRecord(anchor.height + 2, chainId = "solana-mainnet", hash = "c".repeat(64)))
        }
        // Simulate a crash after the signed record was saved but before the checkpoint file advanced.
        checkpointFile.delete()
        testRecordStore.save(verified, byteArrayOf(1), "TEE", 200)
        val recovered = CheckpointStore(context) { testRecordStore.read() }.getOrCreateDefault()
        assertEquals(verified.slot, recovered.height)
        recordFile.delete(); File(context.filesDir, "attestation-v1.json.bak").delete(); checkpointFile.delete()
    }

    @Test fun manualCheckCannotQueueWhenChargingWifiOrBatteryConditionsFail() {
        var calls = 0
        val blockedCases = listOf(
            WifiReadiness(charging = false, wifi = true, unmetered = true, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = false, unmetered = true, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = false, batteryNotLow = true),
            WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = false)
        )
        blockedCases.forEach { assertEquals(ManualCheckGate.WAIT_MESSAGE, ManualCheckGate.request(it) { calls++ }) }
        assertEquals(0, calls)
        val accepted = ManualCheckGate.request(WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = true)) { calls++ }
        assertEquals("확인 작업을 예약했습니다", accepted)
        assertEquals(1, calls)
    }

    @Test fun windowInsetsAreAppliedToTheScreenRootPadding() {
        val view = android.view.View(RuntimeEnvironment.getApplication()).apply { setPadding(4, 8, 6, 10) }
        WindowInsetPolicy.install(view)
        val insets = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars(), androidx.core.graphics.Insets.of(1, 26, 1, 24))
            .build()
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(view, insets)
        assertEquals(5, view.paddingLeft); assertEquals(34, view.paddingTop)
        assertEquals(7, view.paddingRight); assertEquals(34, view.paddingBottom)
    }

    @Test fun testBitcoinAdapterStandInCannotProduceVerifiedResult() {
        val settings = NodePreferences.bitcoin(RuntimeEnvironment.getApplication())
        val result = BitcoinAdapterBridge.verify(settings)
        assertNotEquals(ResultStatus.VERIFIED, result.status)
        assertNull(result.record)
        assertTrue(result.reasons.any { it.contains("TEST_FAKE_ADAPTER_NEVER_VERIFIES") })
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
            val tx = java.util.Base64.getDecoder().decode(json.getString("rawTransactionBase64"))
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

    private fun fakeRecord(slot: Long, chainId: String = "chain", hash: String = "hash-$slot") = object : AttestationRecord {
        override val slot = slot
        override val blockHash = hash
        override val voteSignaturesHash = "votes"
        override val stakeNumerator = 2L
        override val stakeDenominator = 3L
        override val rpcListHash = "rpcs"
        override val status = ResultStatus.VERIFIED
        override val recordFormatVersion = 1
        override val chainIdentifier = chainId
        override val adapterName = "test"
        override val trustEpoch = 1L
        override val trustSnapshotHash = "snapshot"
        override val blockHashSource = "test"
        override fun canonicalBytes() = "$slot\n$hash\nvotes\n2/3\nrpcs\nverified\n1\n$chainId\ntest\n1\nsnapshot\ntest".toByteArray()
    }

    private fun assertFailsWithMessage(expected: String, block: () -> Unit) {
        try { block(); fail("expected $expected") } catch (e: IllegalArgumentException) { assertEquals(expected, e.message) }
    }
}
