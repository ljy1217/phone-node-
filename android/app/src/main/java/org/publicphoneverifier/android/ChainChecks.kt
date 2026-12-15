package org.publicphoneverifier.android

import android.content.Context
import android.util.AtomicFile
import core.FinalizedPoint
import core.PartHost
import core.PartInfo
import core.PartOutcome
import core.PartStorage
import core.UrlHttp
import core.VerificationPart
import java.io.File

/** Plugs the parts into the host and gives each one its last signed position. New chains are added in part(). */
internal class ChainChecks(private val context: Context, metrics: HttpMeasurement) {
    private val host = PartHost(UrlHttp(), { PartFiles(context, it) }, AndroidEd25519Verifier(), metrics::requestStarted, metrics::responseReceived)

    private fun part(chain: ChainChoice): VerificationPart = when (chain) {
        ChainChoice.BITCOIN -> NodePreferences.bitcoin(context).let {
            bitcoin.BitcoinPart(withSpare(it.sources), FinalizedPoint(it.checkpoint.height, it.checkpoint.hash))
        }
        ChainChoice.ETHEREUM -> ethereum.EthereumPart()
        ChainChoice.SOLANA -> solana.alpenglow.SolanaPart()
    }

    fun run(chain: ChainChoice): PartOutcome =
        host.run(part(chain), RecordStore(context, chain).read()?.let { FinalizedPoint(it.slot, it.blockHash) })

    /** Call only after the signed record is stored. */
    fun commit(chain: ChainChoice, outcome: PartOutcome) = host.commit(part(chain), outcome)

    fun cancel() = host.cancel()

    private fun withSpare(sources: List<String>): List<String> {
        fun name(url: String) = java.net.URI(url).host.lowercase()
        return if (sources.any { name(it) == name(BitcoinDefaults.SPARE) }) sources else sources + BitcoinDefaults.SPARE
    }
}

/** One private folder per part, so no part can read or overwrite another part's notes. */
internal class PartFiles(context: Context, info: PartInfo) : PartStorage {
    private val folder = File(File(context.filesDir, "parts"), info.id)
    override fun read(key: String): String? = AtomicFile(File(folder, key)).let { f ->
        if (f.baseFile.exists()) f.openRead().use { it.readBytes().toString(Charsets.UTF_8) } else null
    }
    override fun write(key: String, text: String) {
        folder.mkdirs()
        val file = AtomicFile(File(folder, key)); val out = file.startWrite()
        try { out.write(text.toByteArray(Charsets.UTF_8)); out.fd.sync(); file.finishWrite(out) } catch (t: Throwable) { file.failWrite(out); throw t }
    }
}
