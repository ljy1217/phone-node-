package ethereum

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigInteger

/** Replays real replies captured from two public operators on 2026-12-15. */
class EthereumLiveTest {
    private val captured = 1_797_314_576_763L
    private fun file(name: String) = listOf("src/test/resources/live/$name", "adapters/ethereum-sync-committee/src/test/resources/live/$name")
        .map(::File).first { it.isFile }.readText()
    private val lodestar = file("lodestar-finality.json")
    private val publicnode = file("publicnode-finality.json")
    private val updates = file("updates-1936-1937.json")
    private val start by lazy { EthereumCheckpoint.initialState() }
    /** Same committee, but an earlier finalized block, as if the app had last run hours ago. */
    private val earlier by lazy { start.copy(finalizedSlot = EthereumCheckpoint.SLOT - 320, finalizedRoot = "ab".repeat(32)) }

    private class Server(val reply: (String, Int) -> BeaconHttpResponse) : BeaconHttpTransport {
        val urls = ArrayList<String>()
        override fun get(url: String, control: BeaconRequestControl, maxResponseBytes: Int): BeaconHttpResponse {
            urls += url
            return reply(url, maxResponseBytes).also { if (it.body.size > maxResponseBytes) throw BeaconHttpException("BEACON_RESPONSE_TOO_LARGE") }
        }
    }
    private fun ok(text: String) = BeaconHttpResponse(200, text.toByteArray())
    /** Serves only the requested periods, as the real API does. */
    private fun updatesFor(url: String): String {
        val from = Regex("start_period=(\\d+)").find(url)!!.groupValues[1].toInt(); val count = Regex("count=(\\d+)").find(url)!!.groupValues[1].toInt()
        val all = com.google.gson.JsonParser.parseString(updates).asJsonArray
        return (from until from + count).filter { it in 1936..1937 }.map { all[it - 1936] }.toString()
    }
    private fun server(first: String = lodestar, second: String = publicnode) = Server { url, _ ->
        when { url.contains("/updates?") -> ok(updatesFor(url)); url.contains("chainsafe") -> ok(first); else -> ok(second) }
    }
    private fun check(state: EthereumLightState, server: BeaconHttpTransport, now: Long = captured, config: EthereumLiveConfig = EthereumLiveConfig()) =
        EthereumLive.check(config, state, JvmEd25519Verifier(), EthereumLiveAdapter(config, state, server, { now }, {}))
    private fun reject(expected: String, state: EthereumLightState, server: BeaconHttpTransport, now: Long = captured, config: EthereumLiveConfig = EthereumLiveConfig()) {
        val r = check(state, server, now, config)
        assertNotEquals(ResultStatus.VERIFIED, r.result.status)
        assertNull(r.nextState); assertNull(r.result.record)
        assertTrue(r.result.reasons.any { it.contains(expected) }, "expected $expected got ${r.result.reasons}")
    }

    @Test fun pinnedStartIsProvenByBundledDataAndRejectsAnotherRoot() {
        assertEquals(EthereumCheckpoint.SLOT, start.finalizedSlot)
        assertEquals(setOf(1937L), start.committees.keys)
        val body = EthereumCheckpoint::class.java.getResourceAsStream("/ethereum/mainnet-bootstrap-15874144.json")!!.readBytes()
        assertThrows(IllegalArgumentException::class.java) { EthereumCheckpoint.fromBootstrap(body, "00".repeat(32)) }
        val key = start.committees.values.single().publicKeys[7].hex()
        val changed = body.toString(Charsets.UTF_8).replaceFirst(key, start.committees.values.single().publicKeys[8].hex())
        assertThrows(IllegalArgumentException::class.java) { EthereumCheckpoint.fromBootstrap(changed.toByteArray(), EthereumCheckpoint.ROOT) }
    }

    @Test fun realRepliesFromTwoOperatorsVerifyWithOnlyTwoSmallRequests() {
        val server = server()
        val r = check(earlier, server)
        assertEquals(ResultStatus.VERIFIED, r.result.status, r.result.reasons.toString())
        assertEquals(EthereumCheckpoint.ROOT, r.result.record!!.blockHash)
        assertEquals(EthereumCheckpoint.SLOT, r.nextState!!.finalizedSlot)
        assertEquals(2, server.urls.size)
        assertTrue(r.bytes < 12_000, "bytes=${r.bytes}")
    }

    @Test fun anOldCheckpointCatchesUpThroughProvenCommittees() {
        // Period 1936's update carries the 1937 committee. Its signer, the 1936 committee, is the next committee proven for 1936,
        // which is not in this capture, so check the proof steps that do not need it and the refusal that follows.
        val data = BeaconApiClient(server(), 1_000_000, BeaconRequestControl()).updates(EthereumLiveConfig.DEFAULT_SOURCES[0], 1936, 2)
        assertEquals(start.committees.values.single().hashTreeRoot().hex(), data[0].nextSyncCommittee!!.hashTreeRoot().hex())
        val wrong = start.copy(finalizedSlot = 15_859_712, finalizedRoot = "ab".repeat(32), committees = mapOf(1936L to start.committees.values.single()))
        reject("SYNC_COMMITTEE_UPDATE_SIGNATURE_MISMATCH", wrong, server())
        val late = EthereumLiveAdapter(EthereumLiveConfig(), earlier, server(), { captured }, {})
        late.prepareTrust(); assertEquals(setOf(1937L), late.nextState().committees.keys)
    }

    @Test fun committeeForTheNextPeriodIsLearnedFromARealUpdate() {
        // Period 1937's real update is signed by the pinned committee and proves committee 1938.
        val next = JsonSlots.shift(lodestar, 8_192)
        val adapter = EthereumLiveAdapter(EthereumLiveConfig(maxFinalityAgeSlots = 20_000), earlier, server(next, next), { captured + 8_192 * 12_000L }, {})
        adapter.prepareTrust()
        assertEquals(setOf(1937L, 1938L), adapter.nextState().committees.keys)
        val result = VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(adapter.evidenceVerifier)).verify(adapter, adapter.prepareTrust())
        assertNotEquals(ResultStatus.VERIFIED, result.status)
    }

    @Test fun changedDataIsNeverVerified() {
        fun both(change: (String) -> String) = server(change(lodestar), change(publicnode))
        val signature = Regex("\"sync_committee_signature\":\"0x([0-9a-f]{192})\"")
        val s1 = signature.find(lodestar)!!.groupValues[1]; val s2 = signature.find(publicnode)!!.groupValues[1]
        reject("SYNC_COMMITTEE_SIGNATURE_MISMATCH", earlier, server(lodestar.replace(s1, s2), publicnode.replace(s2, s1)))
        reject("MISMATCH", earlier, both { it.replace("\"proposer_index\":\"", "\"proposer_index\":\"1") })
        val bits = Regex("\"sync_committee_bits\":\"0x[0-9a-f]{128}\"")
        reject("SYNC_COMMITTEE_QUORUM_MISMATCH", earlier, both { it.replace(bits, "\"sync_committee_bits\":\"0x" + "ff".repeat(42) + "00".repeat(22) + "\"") })
        reject("SYNC_COMMITTEE_SIGNATURE_MISMATCH", earlier, both { it.replace(bits, "\"sync_committee_bits\":\"0x" + "ff".repeat(60) + "00".repeat(4) + "\"") })
        reject("EXECUTION_PAYLOAD_BRANCH_INVALID", earlier, both { it.replace("\"gas_used\":\"", "\"gas_used\":\"1") })
        reject("", earlier, both { it.dropLast(10) })
    }

    @Test fun rollbackRepeatStaleAndFutureDataAreRefused() {
        reject("CHECKPOINT_ROLLBACK", start.copy(finalizedSlot = EthereumCheckpoint.SLOT + 32), server())
        reject(EthereumLiveAdapter.NO_NEW, start, server())
        reject("FINALIZED_ROOT_CONFLICT_MISMATCH", start.copy(finalizedRoot = "cd".repeat(32)), server())
        reject("FINALITY_TOO_OLD", earlier, server(), captured + 2 * 86_400_000L)
        reject("SIGNATURE_SLOT_IN_FUTURE", earlier, server(), captured - 3_600_000L)
    }

    @Test fun sourceFailureDisagreementAndLimitsAreNotVerified() {
        reject("BEACON_HTTP_STATUS:500", earlier, Server { url, _ -> if (url.contains("chainsafe")) ok(lodestar) else BeaconHttpResponse(500, ByteArray(0)) })
        reject("TOO_LARGE", earlier, server(), config = EthereumLiveConfig(dataLimitBytes = 6_000))
        reject("BEACON_SOURCES_NOT_AT_SAME_SLOT", earlier, server(lodestar, JsonSlots.shift(publicnode, 0, -32)))
    }

    @Test fun passesTheCommonPartExam() = testkit.PartContract.check(testkit.PartFixture({ EthereumPart(start = { earlier }) }, { url, _ ->
        when { url.contains("/updates?") -> updatesFor(url); url.contains("chainsafe") -> lodestar; else -> publicnode }.toByteArray()
    }, FinalizedPoint(EthereumCheckpoint.SLOT, EthereumCheckpoint.ROOT), captured, mutations = 120))

    @Test fun partKeepsItsStateMovesForwardAndSurvivesDamage() {
        val storage = MemoryStorage()
        val raw = object : RawHttp { override fun send(url: String, jsonBody: String?, timeoutSeconds: Long, maxBytes: Long) =
            HttpReply(200, (if (url.contains("chainsafe")) lodestar else publicnode).toByteArray()) }
        fun host() = PartHost(raw, { storage }, JvmEd25519Verifier(), nowMillis = { captured }, pause = {})
        val part = EthereumPart(start = { earlier })
        val first = host().run(part, null); assertEquals(ResultStatus.VERIFIED, first.result.status, first.result.reasons.toString())
        assertNull(storage.read("state")); host().commit(part, first)
        assertEquals(EthereumCheckpoint.SLOT, EthereumLightState.decode(storage.read("state")!!).finalizedSlot)
        assertEquals(listOf(EthereumLiveAdapter.NO_NEW), host().run(part, null).result.reasons)
        storage.write("state", "ETHLC1|broken"); assertEquals(ResultStatus.VERIFIED, host().run(part, null).result.status)
    }

    @Test fun slowerSourceIsAskedOnceMore() {
        var reads = 0
        val server = Server { url, _ -> if (url.contains("chainsafe")) ok(lodestar) else ok(if (reads++ == 0) JsonSlots.shift(publicnode, 0, -32) else publicnode) }
        assertEquals(ResultStatus.VERIFIED, check(earlier, server).result.status)
        assertEquals(3, server.urls.size)
    }

    @Test fun savedStateRoundTripsAndRejectsDamage() {
        val text = start.encode(); val again = EthereumLightState.decode(text)
        assertEquals(text, again.encode())
        assertEquals(start.committees.values.single().hashTreeRoot().hex(), again.committees.values.single().hashTreeRoot().hex())
        listOf("", "ETHLC1|1|2", text.dropLast(4), text.replace("ETHLC1", "X")).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { EthereumLightState.decode(bad) }
        }
    }

    @Test fun fastKeyAggregationMatchesAddingEveryKey() {
        val c = start.committees.values.single()
        val curve = org.bouncycastle.crypto.bls.BLS12_381G1.createCurve()
        val sum = c.publicKeys.map { org.bouncycastle.crypto.bls.BLS12_381Serialization.decompressG1(it, curve) }.reduce { a, b -> a.add(b) }.normalize()
        assertTrue(sum.equals(org.bouncycastle.crypto.bls.BLS12_381Serialization.decompressG1(c.aggregatePublicKey, curve)))
    }

    /** Moves slots without re-signing, to prove that structure checks run and the result is still refused. */
    private object JsonSlots {
        fun shift(json: String, signatureBy: Long, finalizedBy: Long = 0): String {
            var out = Regex("\"signature_slot\":\"(\\d+)\"").replace(json) { "\"signature_slot\":\"${it.groupValues[1].toBigInteger() + BigInteger.valueOf(signatureBy)}\"" }
            if (finalizedBy != 0L) out = out.replace("\"slot\":\"15874144\"", "\"slot\":\"${15874144 + finalizedBy}\"")
            return out
        }
    }
}
