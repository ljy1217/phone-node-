package ethereum

import core.*
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

class EthereumSyncCommitteeTest {
    private val dir = File("${System.getProperty("user.dir").substringBefore("/adapters/")}/test-vectors/ethereum")
    private val mapper = ObjectMapper()
    private fun fixture(period: Int): JsonNode = mapper.readTree(File(dir, "mainnet-light-client-period-${period}.json"))
    private fun trust(root: JsonNode): TrustSnapshot {
        val keys = root["trustedCommittee"]
        val members = keys.mapIndexed { i, k -> TrustMember(i.toString(), k.asText().removePrefix("0x"), 1L) }
        return TrustSnapshot(root["period"].asLong(), members, chainIdentifier = root["genesisValidatorsRoot"].asText().removePrefix("0x"))
    }
    private fun lightClientUpdate(root: JsonNode): LightClientUpdate {
        val d = root["update"]["data"]
        fun header(node: JsonNode): BeaconHeader {
            val b = node["beacon"]
            return BeaconHeader(b["slot"].asLong(), b["proposer_index"].asLong(), hexBytes(b["parent_root"].asText()),
                hexBytes(b["state_root"].asText()), hexBytes(b["body_root"].asText()))
        }
        return LightClientUpdate(header(d["attested_header"]), header(d["finalized_header"]),
            hexBytes(d["sync_aggregate"]["sync_committee_bits"].asText()),
            hexBytes(d["sync_aggregate"]["sync_committee_signature"].asText()), d["signature_slot"].asLong(),
            hexBytes(root["forkVersion"].asText()), hexBytes(root["genesisValidatorsRoot"].asText()))
    }

    @Test fun `three real mainnet updates pass BLS aggregate verification and core 2 of 3 gate`() {
        for (period in 1929..1931) {
            val f = fixture(period); val t = trust(f); val update = lightClientUpdate(f)
            assertTrue(update.selected().size >= 342)
            val adapter = EthereumSyncCommitteeAdapter(update, t, sha256("vector-rpc-${period}"))
            val result = VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(EthereumSyncCommitteeEvidenceVerifier())).verify(adapter, t)
            assertEquals(ResultStatus.VERIFIED, result.status, "period ${period}: ${result.reasons}")
            assertEquals(update.finalizedPoint().blockHash, result.record!!.blockHash)
        }
    }

    @Test fun `header SSZ root has fixed 32 byte output`() {
        val f = fixture(1931); val h = lightClientUpdate(f).attestedHeader.hashTreeRoot()
        assertEquals(32, h.size)
    }

    @Test fun `tampered aggregate signature does not verify`() {
        val f = fixture(1931); val t = trust(f); val update = lightClientUpdate(f)
        val ev = update.toEvidence(t, sha256("tamper-check"))
        val altered = ev.copy(signatures = ev.signatures.map { s -> s.copy(signature = s.signature.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }) })
        assertThrows(IllegalArgumentException::class.java) { EthereumSyncCommitteeEvidenceVerifier().assess(altered, t, JvmEd25519Verifier()) }
    }
}
