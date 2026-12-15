package solana.alpenglow

import core.*
import java.net.URI

/** Solana in the common plug. The cross-checked validator list is kept in the part's own storage for its epoch. */
class SolanaPart : VerificationPart {
    override val info = PartInfo("solana-alpenglow", "솔라나", PartKind.CHAIN, 2, SolanaAlpenglowAdapter.SOLANA_CHAIN_ID,
        (SolanaLive.CONFIG.certificateSources + SolanaLive.CONFIG.rankMapSources).map { URI(it).host.lowercase() }.toSet(), 2_000_000, 60)

    override fun check(context: PartContext): PartOutcome {
        val http = object : RpcJsonTransport {
            override fun get(url: String, timeoutSeconds: Long, maxBytes: Long) = context.http.get(url, timeoutSeconds, maxBytes).let { RpcResponse(it.status, it.body) }
            override fun post(url: String, jsonBody: String, timeoutSeconds: Long, maxBytes: Long) =
                context.http.post(url, jsonBody, timeoutSeconds, maxBytes).let { RpcResponse(it.status, it.body) }
        }
        return PartOutcome(SolanaLive.check(http, StoredRankMap(context.storage), context.lastVerified?.height ?: 0L, context.signatures, context.pause, info).result)
    }
}

internal class StoredRankMap(private val storage: PartStorage) : RankMapCache {
    override fun load(epoch: Long): RankMap? = runCatching {
        val lines = storage.read("rank-map")!!.split('\n')
        require(lines[0] == sha256(lines.drop(1).joinToString("\n")))
        val (savedEpoch, total) = lines[1].split(' ').map(String::toLong)
        if (savedEpoch != epoch) return null
        RankMap(epoch, total, lines.drop(2).mapIndexed { rank, line -> line.split(' ').let { RankMember(rank, it[0], it[1], decodeHex(it[2]), it[3].toLong()) } })
    }.getOrNull()

    override fun save(map: RankMap) {
        val body = "${map.epoch} ${map.totalStake}\n" + map.members.sortedBy { it.rank }.joinToString("\n") { "${it.votePubkey} ${it.nodePubkey} ${encodeHex(it.blsPublicKey)} ${it.stake}" }
        storage.write("rank-map", sha256(body) + "\n" + body)
    }
}
