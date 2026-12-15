package org.publicphoneverifier.android

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization
import org.junit.Test
import org.junit.runner.RunWith

/** Prints where processor time goes, so battery work is aimed at the real cost. */
@RunWith(AndroidJUnit4::class)
class TimingTest {
    @Test fun blsCosts() {
        fun time(name: String, repeat: Int, work: () -> Unit) {
            repeat(2) { round -> val at = Process.getElapsedCpuTime(); repeat(repeat) { work() }
                Log.i("POND", "SHOT DEVICE COST $name x$repeat round=$round cpuMs=${Process.getElapsedCpuTime() - at}") }
        }
        val c = ethereum.EthereumCheckpoint.initialState().committees.values.single()
        val curve = BLS12_381G1.createCurve()
        val key = BLS12_381Serialization.decompressG1(c.aggregatePublicKey, curve)
        val text = ethereum.EthereumCheckpoint.initialState().encode()
        // Any valid G2 point works for timing; this one is the generator.
        val g2 = core.decodeHex("93e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049334cf11213945d57e5ac7d055d042b7e024aa2b2f08f0a91260805272dc51051c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8")
        time("initialState", 1) { ethereum.EthereumCheckpoint.initialState() }
        time("stateDecode", 1) { ethereum.EthereumLightState.decode(text) }
        time("decompressG1", 100) { BLS12_381Serialization.decompressG1(c.publicKeys[3], curve) }
        time("subgroupG1", 10) { key.multiply(BLS12_381G1.ORDER) }
        val sig = BLS12_381Serialization.decompressG2(g2)
        time("decompressG2", 1) { BLS12_381Serialization.decompressG2(g2) }
        time("pairingVerify", 1) { BLS12_381ProofOfPossession.fastAggregateVerify(arrayOf(key), ByteArray(32), sig) }
    }
}
