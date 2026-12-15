package ethereum

import core.*
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization

/**
 * What the phone keeps between runs. Every field was either pinned in the app or proven by a
 * sync-committee signature, so the next run never needs a bootstrap server.
 */
data class EthereumLightState(
    val finalizedSlot: Long,
    val finalizedRoot: String,
    /** Known committees by sync period: the current one and, once proven, the next one. */
    val committees: Map<Long, SyncCommittee>
) {
    init {
        require(finalizedSlot >= 0 && finalizedRoot.matches(Regex("[0-9a-f]{64}"))) { "ETHEREUM_STATE_INVALID" }
        require(committees.size in 1..2) { "ETHEREUM_STATE_COMMITTEES_INVALID" }
    }

    fun encode(): String = buildString {
        append("ETHLC1|").append(finalizedSlot).append('|').append(finalizedRoot)
        committees.toSortedMap().forEach { (period, c) ->
            append('|').append(period).append(':').append(c.aggregatePublicKey.hex()).append(':')
            c.publicKeys.forEach { append(it.hex()) }
        }
    }

    companion object {
        fun decode(text: String): EthereumLightState {
            val f = text.split('|')
            require(f.size in 4..5 && f[0] == "ETHLC1") { "ETHEREUM_STATE_FORMAT_INVALID" }
            val committees = f.drop(3).associate { entry ->
                val p = entry.split(':')
                require(p.size == 3 && p[1].length == 96 && p[2].length == 512 * 96) { "ETHEREUM_STATE_FORMAT_INVALID" }
                p[0].toLong() to SyncCommittee(p[2].chunked(96).map(::hexBytes), hexBytes(p[1]))
            }
            return EthereumLightState(f[1].toLong(), f[2], committees)
        }
    }
}

/** Pinned start: a finalized mainnet block that two independent operators agreed on (2026-12-15). */
object EthereumCheckpoint {
    const val SLOT = 15_874_144L
    const val ROOT = "9231d2fa68e9191bb5823a44983a04bfffc1e63621135aa3c4bedc9767183cd7"
    private const val RESOURCE = "/ethereum/mainnet-bootstrap-15874144.json"

    /** The bundled data proves itself against ROOT, so it needs no network and no extra trust. */
    fun initialState(): EthereumLightState {
        val body = EthereumCheckpoint::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes() } ?: error("ETHEREUM_BOOTSTRAP_MISSING")
        return fromBootstrap(body, ROOT)
    }

    internal fun fromBootstrap(body: ByteArray, root: String): EthereumLightState {
        val b = BeaconApiClient({ _, _, _ -> error("OFFLINE") }, 1, BeaconRequestControl()).parseBootstrap(body)
        val fork = EthereumMainnet.forkAtSlot(b.header.slot)
        require(b.apiVersion == fork.apiVersion) { "BEACON_API_FORK_VERSION_MISMATCH" }
        require(b.header.hashTreeRoot().hex() == root) { "BOOTSTRAP_CHECKPOINT_ROOT_MISMATCH" }
        require(sszMerkleBranchMatches(b.currentSyncCommittee.hashTreeRoot(), b.currentSyncCommitteeBranch,
            fork.currentCommitteeGindex, b.header.stateRoot)) { "CURRENT_SYNC_COMMITTEE_BRANCH_INVALID" }
        return EthereumLightState(b.header.slot, root, mapOf(EthereumMainnet.period(b.header.slot) to b.currentSyncCommittee))
    }
}

data class EthereumLiveConfig(
    val sources: List<BeaconApiSource> = DEFAULT_SOURCES,
    val dataLimitBytes: Long = 2_000_000,
    /** 64 periods is about 72 days of catching up in one run. */
    val maxPeriodsPerRun: Int = 64,
    /** Finality normally trails by about 13 minutes; older than a day is not "live". */
    val maxFinalityAgeSlots: Long = 7_200
) {
    init {
        require(sources.size >= 2 && sources.map { java.net.URI(it.baseUrl).host.lowercase() }.distinct().size == sources.size &&
            sources.map { it.operatorId.lowercase() }.distinct().size == sources.size) { "TWO_INDEPENDENT_BEACON_SOURCES_REQUIRED" }
        require(dataLimitBytes in 1..HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()) { "DATA_LIMIT_INVALID" }
        require(maxPeriodsPerRun in 1..128 && maxFinalityAgeSlots > 0) { "ETHEREUM_LIVE_LIMITS_INVALID" }
    }
    companion object {
        val DEFAULT_SOURCES = listOf(BeaconApiSource("https://lodestar-mainnet.chainsafe.io", "chainsafe"),
            BeaconApiSource("https://ethereum-beacon-api.publicnode.com", "publicnode"))
    }
}

/**
 * One live check. Order: both sources' finality updates, then any missing committee updates
 * (each proven by the committee already known), then the core engine verifies the BLS evidence.
 */
class EthereumLiveAdapter(
    private val config: EthereumLiveConfig,
    private val state: EthereumLightState,
    private val transport: BeaconHttpTransport = HttpUrlConnectionBeaconTransport(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val control: BeaconRequestControl = BeaconRequestControl(120_000)
) : ChainAdapter {
    override val adapterId = "ethereum-sync-committee-live"
    val evidenceVerifier: EvidenceVerifier = EthereumLiveEvidenceVerifier { signingCommittee }
    private val api = BeaconApiClient(transport, config.dataLimitBytes, control)
    private val committees = state.committees.toSortedMap()
    private var signingCommittee: SyncCommittee? = null
    private var agreed: BeaconLightClientUpdateData? = null

    /** Downloads and proves everything up to the signing committee, and returns it as the trust set. */
    fun prepareTrust(): TrustSnapshot {
        val update = agreedFinality()
        val period = EthereumMainnet.period(update.signatureSlot)
        catchUpTo(period)
        val committee = committees[period] ?: error("SYNC_COMMITTEE_UNKNOWN:$period")
        signingCommittee = committee
        agreed = update
        return TrustSnapshot(period, committee.publicKeys.mapIndexed { i, k -> TrustMember(i.toString(), k.hex(), 1L) },
            chainIdentifier = CHAIN_ID)
    }

    override fun latestFinalized(): FinalizedPoint {
        val header = agreed?.finalizedHeader ?: error("PREPARE_TRUST_NOT_CALLED")
        return FinalizedPoint(header.slot, header.hashTreeRoot().hex())
    }

    override fun fetchEvidence(point: FinalizedPoint): EvidenceFetch {
        val update = agreed ?: error("PREPARE_TRUST_NOT_CALLED")
        val committee = signingCommittee ?: error("PREPARE_TRUST_NOT_CALLED")
        val fingerprints = config.sources.map { core.sha256(it.baseUrl.lowercase()) }.sorted()
        requireFinalityBranch(update)
        val root = ethereumSigningRoot(update.attestedHeader, EthereumMainnet.signingFork(update.signatureSlot).forkVersion, GENESIS_ROOT)
        val signatures = (0 until 512).filter { bit(update.syncCommitteeBits, it) }
            .map { ProofSignature(ALGORITHM, committee.publicKeys[it], root, update.aggregateSignature) }
        return EvidenceFetch(FinalityEvidence.CommitteeSignatures(point, signatures, committeeHash(committee.publicKeys),
            core.sha256(fingerprints.joinToString("\n")), CHAIN_ID), dataUsage(), emptyList(), fingerprints)
    }

    /** Call only after the engine returned VERIFIED for this adapter. */
    fun nextState(): EthereumLightState {
        val point = latestFinalized()
        val keepFrom = committees.keys.last() - 1
        return EthereumLightState(point.height, point.blockHash, committees.filterKeys { it >= keepFrom })
    }

    override fun refreshTrust(current: TrustSnapshot) = current
    override fun dataUsage() = DataUsage(api.bytesReceived, config.dataLimitBytes)

    private fun agreedFinality(): BeaconLightClientUpdateData {
        var updates = config.sources.map(::finality)
        // Operators can be one epoch apart for a few seconds; ask the slower one once more.
        if (updates.map { it.finalizedHeader!!.slot }.distinct().size > 1) {
            pause(RECHECK_PAUSE_MS)
            val newest = updates.maxOf { it.finalizedHeader!!.slot }
            updates = updates.mapIndexed { i, u -> if (u.finalizedHeader!!.slot == newest) u else finality(config.sources[i]) }
            check(updates.map { it.finalizedHeader!!.slot }.distinct().size == 1) { "BEACON_SOURCES_NOT_AT_SAME_SLOT" }
        }
        if (updates.map { it.finalizedHeader!!.hashTreeRoot().hex() }.distinct().size != 1)
            throw EvidenceMismatchException("BEACON_FINALIZED_ROOT_MISMATCH")
        val best = updates.maxByOrNull { u -> (0 until 512).count { bit(u.syncCommitteeBits, it) } }!!
        val header = best.finalizedHeader!!
        val now = EthereumMainnet.slotAt(nowMillis())
        check(best.signatureSlot <= now + CLOCK_TOLERANCE_SLOTS) { "SIGNATURE_SLOT_IN_FUTURE" }
        check(now - header.slot <= config.maxFinalityAgeSlots) { "FINALITY_TOO_OLD" }
        if (header.slot < state.finalizedSlot) throw EvidenceMismatchException("CHECKPOINT_ROLLBACK")
        if (header.slot == state.finalizedSlot) {
            if (header.hashTreeRoot().hex() != state.finalizedRoot) throw EvidenceMismatchException("FINALIZED_ROOT_CONFLICT_MISMATCH")
            error(NO_NEW)
        }
        return best
    }

    private fun finality(source: BeaconApiSource): BeaconLightClientUpdateData =
        api.finalityUpdate(source).also { checkSlots(it); requireNotNull(it.finalizedHeader) { "FINALIZED_HEADER_MISSING" } }

    private fun catchUpTo(period: Long) {
        check(period >= committees.keys.first()) { "SYNC_COMMITTEE_PERIOD_ROLLBACK" }
        while (committees.keys.last() < period) {
            val from = committees.keys.last()
            check(period - from <= config.maxPeriodsPerRun) { "SYNC_PERIOD_CATCHUP_LIMIT_EXCEEDED" }
            val count = minOf(period - from, UPDATES_PER_REQUEST).toInt()
            val updates = fetchUpdates(from, count).sortedBy { it.attestedHeader.slot }
            updates.forEach(::acceptNextCommittee)
            check(committees.keys.last() > from) { "SYNC_COMMITTEE_UPDATE_NOT_AVAILABLE" }
        }
    }

    /** Updates prove themselves, so one answering source is enough; the other is only a spare. */
    private fun fetchUpdates(from: Long, count: Int): List<BeaconLightClientUpdateData> {
        var failure: Exception? = null
        for (source in config.sources) {
            try { return api.updates(source, from, count) } catch (e: Exception) { control.check(); failure = e }
        }
        throw failure ?: IllegalStateException("SYNC_COMMITTEE_UPDATE_NOT_AVAILABLE")
    }

    private fun acceptNextCommittee(update: BeaconLightClientUpdateData) {
        control.check()
        checkSlots(update)
        val attested = EthereumMainnet.period(update.attestedHeader.slot)
        if (attested != committees.keys.last()) return
        // The spec adopts a next committee only from a finalized, two-thirds-signed update of the same period.
        val finalized = update.finalizedHeader ?: return
        if (EthereumMainnet.period(finalized.slot) != attested) return
        val next = update.nextSyncCommittee ?: return
        val signer = committees[EthereumMainnet.period(update.signatureSlot)] ?: return
        requireFinalityBranch(update)
        val fork = EthereumMainnet.forkAtSlot(update.attestedHeader.slot)
        if (!sszMerkleBranchMatches(next.hashTreeRoot(), update.nextSyncCommitteeBranch.orEmpty(), fork.nextCommitteeGindex,
                update.attestedHeader.stateRoot)) throw EvidenceMismatchException("NEXT_SYNC_COMMITTEE_BRANCH_MISMATCH")
        val root = ethereumSigningRoot(update.attestedHeader, EthereumMainnet.signingFork(update.signatureSlot).forkVersion, GENESIS_ROOT)
        if (!SyncCommitteeBls.verify(signer, update.syncCommitteeBits, root, update.aggregateSignature))
            throw EvidenceMismatchException("SYNC_COMMITTEE_UPDATE_SIGNATURE_MISMATCH")
        committees[attested + 1] = next
    }

    private fun requireFinalityBranch(update: BeaconLightClientUpdateData) {
        val fork = EthereumMainnet.forkAtSlot(update.attestedHeader.slot)
        if (!sszMerkleBranchMatches(update.finalizedHeader!!.hashTreeRoot(), update.finalityBranch.orEmpty(), fork.finalizedRootGindex,
                update.attestedHeader.stateRoot)) throw EvidenceMismatchException("FINALITY_BRANCH_MISMATCH")
    }

    private fun checkSlots(update: BeaconLightClientUpdateData) {
        require(update.signatureSlot > update.attestedHeader.slot) { "SIGNATURE_SLOT_NOT_AFTER_ATTESTED_SLOT" }
        update.finalizedHeader?.let { require(update.attestedHeader.slot >= it.slot) { "ATTESTED_SLOT_BEFORE_FINALIZED_SLOT" } }
        if (!hasSyncCommitteeSupermajority(update.syncCommitteeBits)) throw EvidenceMismatchException("SYNC_COMMITTEE_QUORUM_MISMATCH")
    }

    companion object {
        const val CHAIN_ID = "ethereum-mainnet"
        const val NO_NEW = "NO_NEW_FINALIZED_BLOCK"
        internal const val ALGORITHM = "BLS12-381-SYNC-AGG"
        private const val RECHECK_PAUSE_MS = 4_000L
        private const val CLOCK_TOLERANCE_SLOTS = 10L
        private const val UPDATES_PER_REQUEST = 4L
        private val GENESIS_ROOT = hexBytes(EthereumMainnetForks.GENESIS_VALIDATORS_ROOT)
    }
}

/** Rechecks quorum, membership and the aggregate signature for evidence built by EthereumLiveAdapter. */
class EthereumLiveEvidenceVerifier internal constructor(private val committee: () -> SyncCommittee?) : EvidenceVerifier {
    override fun supports(evidence: FinalityEvidence) = evidence is FinalityEvidence.CommitteeSignatures &&
        evidence.chainIdentifier == EthereumLiveAdapter.CHAIN_ID

    override fun assess(evidence: FinalityEvidence, trust: TrustSnapshot, signatures: SignatureVerifier): EvidenceAssessment {
        require(evidence is FinalityEvidence.CommitteeSignatures) { "COMMITTEE_EVIDENCE_REQUIRED" }
        val known = committee() ?: error("SYNC_COMMITTEE_UNKNOWN")
        val keys = known.publicKeys.map { it.hex() }
        fun need(ok: Boolean, reason: String) { if (!ok) throw EvidenceMismatchException(reason) }
        need(trust.members.map { it.authorityKeyHex } == keys && trust.members.all { it.stakeUnits == 1L }, "SYNC_COMMITTEE_TRUST_MISMATCH")
        need(evidence.committeeHash == committeeHash(known.publicKeys), "SYNC_COMMITTEE_HASH_MISMATCH")
        val parts = evidence.signatures
        need(parts.isNotEmpty() && parts.size <= 512 && parts.all { it.algorithm == EthereumLiveAdapter.ALGORITHM &&
            it.message.contentEquals(parts[0].message) && it.signature.contentEquals(parts[0].signature) }, "SYNC_AGGREGATE_MISMATCH")
        // Walk the committee in order: a validator may hold several seats, so match seats, not just keys.
        val bits = ByteArray(64)
        var seat = 0
        parts.forEach { part ->
            val key = part.publicKey.hex()
            while (seat < 512 && keys[seat] != key) seat++
            need(seat < 512, "SYNC_COMMITTEE_MEMBER_MISMATCH")
            bits[seat / 8] = (bits[seat / 8].toInt() or (1 shl (seat % 8))).toByte()
            seat++
        }
        need(hasSyncCommitteeSupermajority(bits), "SYNC_COMMITTEE_QUORUM_MISMATCH")
        need(SyncCommitteeBls.verify(known, bits, parts[0].message, parts[0].signature), "SYNC_COMMITTEE_SIGNATURE_MISMATCH")
        val digest = sha256(parts[0].message + parts[0].signature + bits + evidence.committeeHash.toByteArray()).hex()
        return EvidenceAssessment(evidence.checkpoint, digest, parts.size.toLong(), 512L)
    }
}

/**
 * The committee's own aggregate key is part of the proven committee, so the signers' key is that
 * aggregate minus the few absent members. This replaces up to 512 key operations with a handful.
 */
internal object SyncCommitteeBls {
    fun verify(committee: SyncCommittee, bits: ByteArray, message: ByteArray, signature: ByteArray): Boolean = runCatching {
        val curve = BLS12_381G1.createCurve()
        val absent = (0 until 512).filterNot { bit(bits, it) }
        var key = BLS12_381Serialization.decompressG1(committee.aggregatePublicKey, curve)
        absent.forEach { key = key.subtract(BLS12_381Serialization.decompressG1(committee.publicKeys[it], curve)) }
        key = key.normalize()
        require(!key.isInfinity && key.multiply(BLS12_381G1.ORDER).isInfinity) { "BLS_PUBLIC_KEY_INVALID" }
        BLS12_381ProofOfPossession.fastAggregateVerify(arrayOf(key), message, BLS12_381Serialization.decompressG2(signature))
    }.getOrDefault(false)
}

data class EthereumLiveResult(val result: VerificationResult, val nextState: EthereumLightState?, val bytes: Long)

object EthereumLive {
    fun check(config: EthereumLiveConfig, state: EthereumLightState, signatures: SignatureVerifier,
              adapter: EthereumLiveAdapter = EthereumLiveAdapter(config, state), part: PartInfo? = null): EthereumLiveResult {
        val result = try {
            val trust = adapter.prepareTrust()
            VerificationEngine(signatures, maxBytes = config.dataLimitBytes, evidenceVerifiers = listOf(adapter.evidenceVerifier), part = part).verify(adapter, trust)
        } catch (e: EvidenceMismatchException) { VerificationResult(ResultStatus.MISMATCH, listOf(e.reason), null) }
        catch (e: Exception) { VerificationResult(ResultStatus.UNVERIFIED, listOf(e.message ?: e.javaClass.simpleName), null) }
        val next = if (result.status == ResultStatus.VERIFIED) adapter.nextState() else null
        return EthereumLiveResult(result, next, adapter.dataUsage().bytes)
    }
}
