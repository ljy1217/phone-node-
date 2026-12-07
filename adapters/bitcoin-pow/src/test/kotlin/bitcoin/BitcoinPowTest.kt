package bitcoin

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import core.*
import java.io.File

class BitcoinPowTest {
    private val dir = File("${System.getProperty("user.dir").substringBefore("/adapters/")}/test-vectors/bitcoin")
    private val lines by lazy { File(dir, "mainnet-headers-836640-838662.hex").readLines() }
    private val checkpoint = BitcoinCheckpoint(836640, "0000000000000000000039728b715f07b8bfddb8f3fdce8b8481c28834e07b4b")
    private fun vectors() = BitcoinPowVerifier.fromHexLines(lines)

    @Test fun `real mainnet chain crosses retarget and reaches six confirmations`() {
        assertEquals(2023, lines.size)
        val a = BitcoinPowVerifier(checkpoint).verify(vectors())
        assertEquals(838662, a.tip.height)
        assertEquals(838656, a.finalized.height)
        assertEquals(2022, a.headersChecked)
        assertTrue(a.cumulativeWork.signum() > 0)
    }

    @Test fun `difficulty adjustment boundary uses prior 2016 block interval`() {
        val a = BitcoinPowVerifier(checkpoint).verify(vectors())
        assertEquals(838656L, a.finalized.height)
    }

    @Test fun `checkpoint mismatch is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier(checkpoint.copy(hash = "00".repeat(32))).verify(vectors())
        }
    }

    @Test fun `broken previous hash link is rejected`() {
        val v = vectors().toMutableList(); v[20] = v[20].clone().also { it[4] = (it[4].toInt() xor 1).toByte() }
        assertTrue(assertThrows(IllegalArgumentException::class.java) { BitcoinPowVerifier(checkpoint).verify(v) }.message!!.startsWith("PREVIOUS_HASH_MISMATCH"))
    }

    @Test fun `altered nonce fails proof of work`() {
        val v = vectors().toMutableList(); v[1] = v[1].clone().also { it[79] = (it[79].toInt() xor 1).toByte() }
        assertTrue(assertThrows(IllegalArgumentException::class.java) { BitcoinPowVerifier(checkpoint).verify(v) }.message!!.startsWith("PROOF_OF_WORK_INVALID"))
    }

    @Test fun `too short chain is rejected`() {
        assertEquals("SHORT_FAKE_CHAIN", assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier(checkpoint).verify(vectors().take(6))
        }.message)
    }

    @Test fun `valid work headers enter the unchanged core extension port`() {
        val trust = TrustSnapshot(0, emptyList(), checkpoint = FinalizedPoint(checkpoint.height, checkpoint.hash),
            chainIdentifier = BitcoinWorkHeadersEvidenceVerifier.BITCOIN_MAINNET_GENESIS)
        val adapter = BitcoinPowAdapter(checkpoint, vectors())
        val result = VerificationEngine(JvmEd25519Verifier(), evidenceVerifiers = listOf(BitcoinWorkHeadersEvidenceVerifier()))
            .verify(adapter, trust)
        assertEquals(ResultStatus.VERIFIED, result.status, result.reasons.toString())
        assertEquals(838656, result.record!!.slot)
    }
}
