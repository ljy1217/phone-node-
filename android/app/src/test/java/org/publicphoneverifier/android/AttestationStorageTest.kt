package org.publicphoneverifier.android

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import core.AttestationRecord
import core.ResultStatus

@RunWith(RobolectricTestRunner::class)
class AttestationStorageTest {
    @Test fun certificateChainUsesAtomicStorageAndChecksItsHash() {
        val context: Context = RuntimeEnvironment.getApplication()
        val path = File(context.filesDir, "key-attestation-chain-v1.json")
        path.delete(); File(context.filesDir, "key-attestation-chain-v1.json.bak").delete()
        val store = AttestationChainStore(context)
        val hash = store.save(listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
        assertEquals(hash, store.read(hash).sha256)
        path.writeText("{\"version\":1,\"sha256\":\"$hash\",\"certificates\":[\"AQID\",\"BAU=\"]}")
        assertThrows(IllegalArgumentException::class.java) { store.read("00".repeat(32)) }
        path.delete(); File(context.filesDir, "key-attestation-chain-v1.json.bak").delete()
    }

    @Test fun signedRecordStoresTheCertificateChainHashBesideItsSignature() {
        val context: Context = RuntimeEnvironment.getApplication()
        val chainPath = File(context.filesDir, "key-attestation-chain-v1.json")
        val recordPath = File(context.filesDir, "attestation-v1.json")
        chainPath.delete(); File(context.filesDir, "key-attestation-chain-v1.json.bak").delete()
        recordPath.delete(); File(context.filesDir, "attestation-v1.json.bak").delete()
        val chainHash = AttestationChainStore(context).save(listOf(byteArrayOf(8, 9, 10)))
        val store = RecordStore(context) { _, _ -> true }
        store.save(fakeRecord(), byteArrayOf(3, 4), "TEE", 900, chainHash)
        assertEquals(chainHash, store.read()!!.certificateChainHash)
        chainPath.delete(); File(context.filesDir, "key-attestation-chain-v1.json.bak").delete()
        recordPath.delete(); File(context.filesDir, "attestation-v1.json.bak").delete()
    }

    private fun fakeRecord() = object : AttestationRecord {
        override val slot = 42L
        override val blockHash = "a".repeat(64)
        override val voteSignaturesHash = "votes"
        override val stakeNumerator = 2L
        override val stakeDenominator = 3L
        override val rpcListHash = "rpcs"
        override val status = ResultStatus.VERIFIED
        override val recordFormatVersion = 1
        override val chainIdentifier = "bitcoin-mainnet"
        override val adapterName = "test"
        override val trustEpoch = 0L
        override val trustSnapshotHash = "snapshot"
        override val blockHashSource = "test"
        override fun canonicalBytes() = "42\n${"a".repeat(64)}\nvotes\n2/3\nrpcs\nverified\n1\nbitcoin-mainnet\ntest\n0\nsnapshot\ntest".toByteArray()
    }
}
