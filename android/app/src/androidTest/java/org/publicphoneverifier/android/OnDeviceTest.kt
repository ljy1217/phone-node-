package org.publicphoneverifier.android

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import core.ResultStatus
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs inside real Android against real public servers. The hardware key is not covered: emulators have none. */
@RunWith(AndroidJUnit4::class)
class OnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun check(chain: ChainChoice) {
        var last = ""
        repeat(3) { attempt ->
            val http = HttpMeasurement(); val cpu = Process.getElapsedCpuTime(); val at = System.currentTimeMillis()
            val r = ChainChecks(context, http).run(chain).result
            last = "SHOT DEVICE ${chain.name} try=$attempt ${r.status} height=${r.record?.slot} bytes=${http.receivedBytes()} requests=${http.requests()} " +
                "cpuMs=${Process.getElapsedCpuTime() - cpu} ms=${System.currentTimeMillis() - at} reasons=${r.reasons}"
            Log.i("POND", last)
            if (r.status == ResultStatus.VERIFIED && chain != ChainChoice.SOLANA) return
            if (r.status == ResultStatus.VERIFIED && attempt > 0) return // Solana twice: the second run uses the saved list
            Thread.sleep(3_000)
        }
        assertTrue(last, last.contains("VERIFIED") && !last.contains("UNVERIFIED"))
    }

    @Test fun samplePart() {
        val r = signedlog.SignedLogSample.run(AndroidEd25519Verifier())
        Log.i("POND", "SHOT DEVICE SAMPLE $r"); assertTrue(r.passed)
    }
    @Test fun bitcoin() = check(ChainChoice.BITCOIN)
    @Test fun ethereum() = check(ChainChoice.ETHEREUM)
    @Test fun solana() = check(ChainChoice.SOLANA)
}
