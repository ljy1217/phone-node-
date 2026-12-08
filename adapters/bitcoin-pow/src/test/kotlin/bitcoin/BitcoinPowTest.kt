package bitcoin

import core.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BitcoinPowTest {
    @Test fun parsesMainnetGenesisAndChecksProofOfWork() {
        val header = BitcoinHeader.fromHex(GENESIS)
        assertEquals(0L, header.timestamp - 1_231_006_505L)
        assertEquals(GENESIS_HASH, header.hash)
        BitcoinPowVerifier.checkProofOfWork(header)
    }

    @Test fun rejectsWrongCheckpointAndPreviousLink() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(listOf(BitcoinHeader.fromHex(GENESIS).raw), 0, "00".repeat(32))
        }
        val bad = BitcoinHeader.fromHex(GENESIS).raw.copyOf().also { b -> for (i in 4 until 36) b[i] = 0x11 }
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinPowVerifier.verify(listOf(BitcoinHeader.fromHex(GENESIS).raw, bad), 0, GENESIS_HASH)
        }
    }

    @Test fun rejectsInvalidTargetAndProofOfWork() {
        assertThrows(IllegalArgumentException::class.java) { BitcoinHeader.decodeCompactTarget(0x1d80ffffL) }
        val raw = BitcoinHeader.fromHex(GENESIS).raw.copyOf()
        raw[76] = (BitcoinHeader.uint32LE(raw, 76) + 1).toByte()
        val changed = BitcoinHeader.fromBytes(raw)
        assertThrows(IllegalArgumentException::class.java) { BitcoinPowVerifier.checkProofOfWork(changed) }
    }

    @Test fun evidenceVerifierRequiresBitcoinTrustCheckpoint() {
        val evidence = FinalityEvidence.WorkHeaders(
            checkpoint = FinalizedPoint(0, GENESIS_HASH), headers = listOf(BitcoinHeader.fromHex(GENESIS).raw),
            workTarget = BitcoinEvidenceMeta(0, GENESIS_HASH, listOf(6, 6), 6,
                BitcoinHeader.fromHex(GENESIS).work, emptyMap()).encode(),
            rpcSetHash = "ab".repeat(32), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID
        )
        val trust = TrustSnapshot(0, emptyList(), chainIdentifier = BitcoinLiveAdapter.MAINNET_CHAIN_ID)
        val result = BitcoinWorkHeadersEvidenceVerifier().assess(evidence, trust, SignatureVerifier { _, _, _, _ -> false })
        assertTrue(result.reasons.contains("BITCOIN_TRUST_CHECKPOINT_REQUIRED"))
    }

    private fun makeHeader(previousDisplayHash: String, bits: Long, timestamp: Long): ByteArray {
        val b = ByteArray(80)
        put32(b, 0, 1)
        val prev = BitcoinHeader.hexToBytes(previousDisplayHash).reversedArray()
        prev.copyInto(b, 4)
        ByteArray(32) { it.toByte() }.copyInto(b, 36)
        put32(b, 68, timestamp)
        put32(b, 72, bits)
        var nonce = 0L
        while (true) {
            put32(b, 76, nonce)
            if (runCatching { BitcoinPowVerifier.checkProofOfWork(BitcoinHeader.fromBytes(b)) }.isSuccess) return b.copyOf()
            nonce++
        }
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { bytes[offset + it] = (value ushr (8 * it)).toByte() }
    }

    companion object {
        const val GENESIS_HASH = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
        const val GENESIS_BITS = 0x1d00ffffL
        const val GENESIS = "01000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
            "29ab5f49ffff001d1dac2b7c"
    }
}
