package ethereum

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/** Consensus types, fork rules and strict Beacon API parsing. Network order and trust rules live in EthereumLive.kt. */
data class SyncCommittee(val publicKeys: List<ByteArray>, val aggregatePublicKey: ByteArray) {
    init {
        require(publicKeys.size == 512) { "SYNC_COMMITTEE_SIZE_INVALID" }
        require(publicKeys.all { it.size == 48 } && aggregatePublicKey.size == 48) { "SYNC_COMMITTEE_KEY_LENGTH_INVALID" }
    }

    fun hashTreeRoot(): ByteArray {
        val keysRoot = merkleize(publicKeys.map(::bytes48Root))
        return sha256(keysRoot + bytes48Root(aggregatePublicKey))
    }
}

private fun bytes48Root(value: ByteArray): ByteArray {
    require(value.size == 48)
    val chunks = listOf(value.copyOfRange(0, 32), value.copyOfRange(32, 48) + ByteArray(16))
    return sha256(chunks[0] + chunks[1])
}

data class EthereumForkRule(
    val activationEpoch: Long,
    val apiVersion: String,
    val forkVersion: ByteArray,
    val currentCommitteeGindex: Long,
    val nextCommitteeGindex: Long,
    val finalizedRootGindex: Long,
)

/** Mainnet constants copied from the official consensus-specs mainnet configuration. */
object EthereumMainnetForks {
    const val GENESIS_VALIDATORS_ROOT = "4b363db94e286120d76eb905340fdd4e54bfe9f06bf33ff6cf5ad27f511bfe95"
    const val GENESIS_TIME_SECONDS = 1_606_824_023L
    private val old = Triple(54L, 55L, 105L)
    private val electra = Triple(86L, 87L, 169L)
    private val fixedRules: List<EthereumForkRule> = listOf(
        rule(0, "phase0", "00000000", old),
        rule(74_240, "altair", "01000000", old),
        rule(144_896, "bellatrix", "02000000", old),
        rule(194_048, "capella", "03000000", old),
        rule(269_568, "deneb", "04000000", old),
        rule(364_032, "electra", "05000000", electra),
        rule(411_392, "fulu", "06000000", electra),
    )
    val rules: List<EthereumForkRule> get() = fixedRules.map { it.copy(forkVersion = it.forkVersion.clone()) }

    private fun rule(epoch: Long, name: String, version: String, indices: Triple<Long, Long, Long>) =
        EthereumForkRule(epoch, name, hexBytes(version), indices.first, indices.second, indices.third)
}

internal object EthereumMainnet {
    const val SLOTS_PER_EPOCH = 32L
    const val SLOTS_PER_PERIOD = 8_192L
    fun period(slot: Long): Long { require(slot >= 0) { "SLOT_INVALID" }; return slot / SLOTS_PER_PERIOD }
    fun slotAt(nowMillis: Long): Long = ((nowMillis / 1_000L - EthereumMainnetForks.GENESIS_TIME_SECONDS) / 12L).coerceAtLeast(0L)
    /** Signatures use the fork of the slot before signature_slot (consensus light-client rule). */
    fun signingFork(signatureSlot: Long) = forkAtSlot(maxOf(signatureSlot, 1L) - 1L)
    fun forkAtSlot(slot: Long): EthereumForkRule {
        require(slot >= 0) { "SLOT_INVALID" }
        return EthereumMainnetForks.rules.last { it.activationEpoch <= slot / SLOTS_PER_EPOCH }
    }
}

data class LightClientBootstrapData(val apiVersion: String, val header: BeaconHeader,
    val currentSyncCommittee: SyncCommittee, val currentSyncCommitteeBranch: List<ByteArray>)

data class BeaconLightClientUpdateData(
    val apiVersion: String,
    val attestedHeader: BeaconHeader,
    val finalizedHeader: BeaconHeader?,
    val finalityBranch: List<ByteArray>?,
    val nextSyncCommittee: SyncCommittee?,
    val nextSyncCommitteeBranch: List<ByteArray>?,
    val syncCommitteeBits: ByteArray,
    val aggregateSignature: ByteArray,
    val signatureSlot: Long,
)

internal fun sszMerkleBranchMatches(leafRoot: ByteArray, branch: List<ByteArray>, generalizedIndex: Long,
    expectedRoot: ByteArray): Boolean {
    if (leafRoot.size != 32 || expectedRoot.size != 32 || generalizedIndex <= 1) return false
    val expectedDepth = 63 - java.lang.Long.numberOfLeadingZeros(generalizedIndex)
    if (branch.size != expectedDepth || branch.any { it.size != 32 }) return false
    var value = leafRoot
    var index = generalizedIndex
    for (sibling in branch) {
        value = if ((index and 1L) == 0L) sha256(value + sibling) else sha256(sibling + value)
        index = index ushr 1
    }
    return index == 1L && value.contentEquals(expectedRoot)
}

internal fun ethereumSigningRoot(header: BeaconHeader, forkVersion: ByteArray, genesisValidatorsRoot: ByteArray): ByteArray {
    require(forkVersion.size == 4 && genesisValidatorsRoot.size == 32) { "ETHEREUM_DOMAIN_INPUT_INVALID" }
    val forkDataRoot = sha256(forkVersion + ByteArray(28) + genesisValidatorsRoot)
    val domain = hexBytes("07000000") + forkDataRoot.copyOfRange(0, 28)
    return sha256(header.hashTreeRoot() + domain)
}

internal fun hasSyncCommitteeSupermajority(bits: ByteArray): Boolean =
    bits.size == 64 && (0 until 512).count { bit(bits, it) } >= 342

internal class BeaconApiClient(
    private val transport: BeaconHttpTransport,
    private val maxTotalBytes: Long,
    private val control: BeaconRequestControl,
) {
    var bytesReceived: Long = 0
        private set

    fun bootstrap(source: BeaconApiSource, root: String): LightClientBootstrapData {
        return parseBootstrap(request(source.bootstrapUrl(root)).body)
    }

    fun parseBootstrap(body: ByteArray): LightClientBootstrapData {
        val parsed = envelope(body)
        val data = parsed.second
        val header = parseHeader(data.objectOrThrow("header"))
        val committeeObject = data.objectOrThrow("current_sync_committee")
        val committee = parseCommittee(committeeObject)
        val branch = parseBranch(data.arrayOrThrow("current_sync_committee_branch"))
        return LightClientBootstrapData(parsed.first, header, committee, branch)
    }

    fun updates(source: BeaconApiSource, startPeriod: Long, count: Int): List<BeaconLightClientUpdateData> {
        val body = request(source.updatesUrl(startPeriod, count)).body
        val root = parseJson(body)
        require(root.isJsonArray) { "BEACON_UPDATES_DATA_MISSING" }
        val data = root.asJsonArray
        require(data.size() <= count) { "BEACON_UPDATES_COUNT_EXCEEDED" }
        return data.map { parseUpdateEnvelope(it.asJsonObject, requireFinalized = false) }
    }

    fun finalityUpdate(source: BeaconApiSource): BeaconLightClientUpdateData {
        val response = request(source.finalityUpdateUrl())
        return parseUpdateEnvelope(parseJson(response.body).asJsonObject, requireFinalized = true)
    }

    private fun envelope(bytes: ByteArray): Pair<String, JsonObject> {
        val root = parseJson(bytes).asJsonObject
        val version = root.requiredString("version").lowercase(Locale.ROOT)
        val data = root.objectOrThrow("data")
        return version to data
    }

    private fun parseUpdateEnvelope(envelope: JsonObject, requireFinalized: Boolean): BeaconLightClientUpdateData {
        val version = envelope.requiredString("version").lowercase(Locale.ROOT)
        val data = envelope.objectOrThrow("data")
        val attested = parseHeader(data.objectOrThrow("attested_header"))
        require(version.equals(EthereumMainnet.forkAtSlot(attested.slot).apiVersion, true)) { "BEACON_API_FORK_VERSION_MISMATCH" }
        val rawFinalityBranch = data.get("finality_branch")?.takeUnless { it.isJsonNull }?.let { parseBranch(it.asJsonArray) }
        val hasFinality = rawFinalityBranch?.any { node -> node.any { it != 0.toByte() } } == true
        val finalized = if (hasFinality) data.get("finalized_header")?.takeUnless { it.isJsonNull }?.let { parseHeader(it.asJsonObject) }
            else null
        val finalityBranch = if (hasFinality) rawFinalityBranch else null
        if (requireFinalized) require(finalized != null && finalityBranch != null) { "FINALITY_DATA_MISSING" }
        val rawNextBranch = data.get("next_sync_committee_branch")?.takeUnless { it.isJsonNull }?.let { parseBranch(it.asJsonArray) }
        val hasNext = rawNextBranch?.any { node -> node.any { it != 0.toByte() } } == true
        val next = if (hasNext) data.get("next_sync_committee")?.takeUnless { it.isJsonNull }?.let { parseCommittee(it.asJsonObject) }
            else null
        val nextBranch = if (hasNext) rawNextBranch else null
        if (hasNext) require(next != null && nextBranch != null) { "NEXT_SYNC_COMMITTEE_DATA_MISSING" }
        val syncAggregate = data.objectOrThrow("sync_aggregate")
        return BeaconLightClientUpdateData(version,
            attested, finalized, finalityBranch, next, nextBranch,
            parseHex(syncAggregate.requiredString("sync_committee_bits"), 64),
            parseHex(syncAggregate.requiredString("sync_committee_signature"), 96),
            data.requiredLong("signature_slot"))
    }

    internal fun parseHeader(obj: JsonObject): BeaconHeader {
        val beacon = obj.objectOrThrow("beacon")
        val header = BeaconHeader(beacon.requiredLong("slot"), beacon.requiredLong("proposer_index"),
            parseHex(beacon.requiredString("parent_root"), 32), parseHex(beacon.requiredString("state_root"), 32),
            parseHex(beacon.requiredString("body_root"), 32))
        val rule = EthereumMainnet.forkAtSlot(header.slot)
        val capellaActive = header.slot / EthereumMainnet.SLOTS_PER_EPOCH >= 194_048L
        if (capellaActive) {
            val execution = obj.objectOrThrow("execution")
            val branch = parseBranch(obj.arrayOrThrow("execution_branch"))
            val executionRoot = executionPayloadHeaderRoot(execution, rule.apiVersion)
            require(sszMerkleBranchMatches(executionRoot, branch, 25L, header.bodyRoot)) { "EXECUTION_PAYLOAD_BRANCH_INVALID" }
        } else {
            require(!obj.has("execution") && !obj.has("execution_branch")) { "PRE_CAPELLA_HEADER_SHAPE_INVALID" }
        }
        return header
    }

    private fun executionPayloadHeaderRoot(obj: JsonObject, apiVersion: String): ByteArray {
        val baseFields = mutableListOf(
            parseHex(obj.requiredString("parent_hash"), 32),
            parseHex(obj.requiredString("fee_recipient"), 20).let { it + ByteArray(12) },
            parseHex(obj.requiredString("state_root"), 32),
            parseHex(obj.requiredString("receipts_root"), 32),
            bytes256Root(parseHex(obj.requiredString("logs_bloom"), 256)),
            parseHex(obj.requiredString("prev_randao"), 32),
            uint64Root(obj.requiredLong("block_number")),
            uint64Root(obj.requiredLong("gas_limit")),
            uint64Root(obj.requiredLong("gas_used")),
            uint64Root(obj.requiredLong("timestamp")),
            extraDataRoot(parseVariableHex(obj.requiredString("extra_data"))),
            uint256Root(obj.requiredString("base_fee_per_gas")),
            parseHex(obj.requiredString("block_hash"), 32),
            parseHex(obj.requiredString("transactions_root"), 32),
            parseHex(obj.requiredString("withdrawals_root"), 32),
        )
        if (apiVersion != "capella") {
            baseFields += uint64Root(obj.requiredLong("blob_gas_used"))
            baseFields += uint64Root(obj.requiredLong("excess_blob_gas"))
        }
        return merkleize(baseFields)
    }

    private fun bytes256Root(value: ByteArray): ByteArray {
        require(value.size == 256)
        return merkleize(value.toList().chunked(32).map { chunk -> chunk.toByteArray() })
    }

    private fun extraDataRoot(value: ByteArray): ByteArray {
        require(value.size <= 32) { "EXECUTION_EXTRA_DATA_TOO_LONG" }
        val chunk = value + ByteArray(32 - value.size)
        return sha256(chunk + uint64Root(value.size.toLong()))
    }

    private fun uint256Root(value: String): ByteArray {
        val n = value.toBigIntegerOrNull() ?: error("BEACON_UINT256_INVALID")
        require(n.signum() >= 0 && n.bitLength() <= 256) { "BEACON_UINT256_OUT_OF_RANGE" }
        val bigEndian = n.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, 33) else it }
        require(bigEndian.size <= 32) { "BEACON_UINT256_OUT_OF_RANGE" }
        return ByteArray(32).also { out -> bigEndian.reversedArray().copyInto(out) }
    }

    private fun parseVariableHex(value: String): ByteArray {
        require(value.length <= 66) { "EXECUTION_EXTRA_DATA_TOO_LONG" }
        require(value.startsWith("0x") && value.length % 2 == 0 && value.drop(2).all { it.digitToIntOrNull(16) != null }) {
            "BEACON_HEX_INVALID"
        }
        return hexBytes(value)
    }

    private fun parseCommittee(obj: JsonObject): SyncCommittee {
        val publicKeys = obj.arrayOrThrow("pubkeys")
        require(publicKeys.size() == SYNC_COMMITTEE_SIZE) { "SYNC_COMMITTEE_SIZE_INVALID" }
        val keys = publicKeys.map { parseHex(it.asString, 48) }
        return SyncCommittee(keys, parseHex(obj.requiredString("aggregate_pubkey"), 48))
    }

    private fun parseBranch(array: JsonArray): List<ByteArray> {
        require(array.size() <= MAX_MERKLE_BRANCH_DEPTH) { "BEACON_BRANCH_TOO_DEEP" }
        return array.map { parseHex(it.asString, 32) }
    }

    private fun parseJson(bytes: ByteArray): JsonElement {
        require(bytes.isNotEmpty()) { "BEACON_RESPONSE_EMPTY" }
        val text = bytes.toString(Charsets.UTF_8)
        BeaconJsonBounds.check(text)
        return try { JsonParser.parseString(text) } catch (e: RuntimeException) { throw IllegalArgumentException("BEACON_JSON_INVALID", e) }
    }

    private fun countBytes(count: Int) {
        bytesReceived = Math.addExact(bytesReceived, count.toLong())
        require(bytesReceived <= maxTotalBytes) { "BEACON_TOTAL_RESPONSE_TOO_LARGE:$bytesReceived" }
    }

    internal fun request(url: String): BeaconHttpResponse {
        control.check()
        val remaining = maxTotalBytes - bytesReceived
        require(remaining > 0) { "BEACON_TOTAL_RESPONSE_TOO_LARGE:$bytesReceived" }
        val perRequest = minOf(remaining, HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()).toInt()
        val response = transport.get(url, control, perRequest)
        countBytes(response.bytesReceived)
        require(response.statusCode == 200) { "BEACON_HTTP_STATUS:${response.statusCode}" }
        return response
    }
}

private const val SYNC_COMMITTEE_SIZE = 512
private const val MAX_MERKLE_BRANCH_DEPTH = 16

/** Reject pathological JSON before Gson allocates a full object tree. */
internal object BeaconJsonBounds {
    const val MAX_DEPTH = 32
    const val MAX_STRUCTURAL_TOKENS = 32_768
    const val MAX_STRING_CHARS = 262_144

    fun check(text: String) {
        require(text.isNotEmpty()) { "BEACON_RESPONSE_EMPTY" }
        var depth = 0
        var tokens = 0
        var stringChars = 0
        var inString = false
        var escaped = false
        var inPrimitive = false
        for (char in text) {
            if (inString) {
                if (escaped) escaped = false
                else when (char) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                    else -> {
                        stringChars++
                        require(stringChars <= MAX_STRING_CHARS) { "BEACON_JSON_STRING_TOO_LONG" }
                    }
                }
                continue
            }
            if (char.isWhitespace()) {
                inPrimitive = false
                continue
            }
            when (char) {
                '"' -> { inPrimitive = false; inString = true; stringChars = 0; tokens++ }
                '{', '[' -> { inPrimitive = false; depth++; tokens++; require(depth <= MAX_DEPTH) { "BEACON_JSON_DEPTH_LIMIT" } }
                '}', ']' -> { inPrimitive = false; depth--; tokens++; require(depth >= 0) { "BEACON_JSON_INVALID" } }
                ',', ':' -> { inPrimitive = false; tokens++ }
                else -> if (!inPrimitive) { inPrimitive = true; tokens++ }
            }
            require(tokens <= MAX_STRUCTURAL_TOKENS) { "BEACON_JSON_TOKEN_LIMIT" }
        }
        require(!inString && depth == 0) { "BEACON_JSON_INVALID" }
    }
}

private fun JsonObject.requiredString(name: String): String {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(!value.isJsonNull && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "BEACON_JSON_FIELD_INVALID:$name" }
    return value.asString
}

private fun JsonObject.requiredLong(name: String): Long {
    val value = requiredString(name)
    return value.toLongOrNull() ?: error("BEACON_JSON_NUMBER_INVALID:$name")
}

private fun JsonObject.objectOrThrow(name: String): JsonObject {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(value.isJsonObject) { "BEACON_JSON_OBJECT_INVALID:$name" }
    return value.asJsonObject
}

private fun JsonObject.arrayOrThrow(name: String): JsonArray {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(value.isJsonArray) { "BEACON_JSON_ARRAY_INVALID:$name" }
    return value.asJsonArray
}

private fun parseHex(value: String, exactBytes: Int): ByteArray {
    require(value.startsWith("0x") && value.length == 2 + exactBytes * 2 && value.drop(2).all { it.digitToIntOrNull(16) != null }) {
        "BEACON_HEX_INVALID"
    }
    return hexBytes(value)
}
