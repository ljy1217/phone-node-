package org.publicphoneverifier.android

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import core.AttestationRecord
import core.ResultStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PondTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val now = 1_797_314_576_763L
    private val ready = WifiReadiness(charging = true, wifi = true, unmetered = true, batteryNotLow = true)

    private fun run(chain: ChainChoice, outcome: RunOutcome, reason: String, minutesAgo: Long, height: Long? = null) = ExecutionMeasurement(
        now - minutesAgo * 60_000, now - minutesAgo * 60_000 + 2_000, 2_000, 10_180, 2, 82, 82, 320, 321, true, true, "${outcome.name}:$reason", chain.name, 900, height)
    private fun input(ready: WifiReadiness = this.ready, selected: ChainChoice = ChainChoice.SOLANA, empty: Boolean = false, solana: NodeStatusStore.Chain? = null) = HomeState.Input(
        now, "Galaxy S24", "폰드 1", ready, BatteryReading(325, true, 82), true, selected, ChainChoice.entries, null,
        if (empty) ChainChoice.entries.associateWith { NodeStatusStore.Chain(0, null, "", null, 0) } else mapOf(
            ChainChoice.SOLANA to (solana ?: NodeStatusStore.Chain(now - 60_000, RunOutcome.VERIFIED, "OK", 481_703_185, now - 60_000)),
            ChainChoice.BITCOIN to NodeStatusStore.Chain(now - 60_000, RunOutcome.NO_NEW_BLOCK, "NO_NEW_CONFIRMED_HEADERS", 980_235, now - 60_000),
            ChainChoice.ETHEREUM to NodeStatusStore.Chain(now - 60_000, RunOutcome.FAILED, "BEACON_HTTP_STATUS:503", 15_874_176, now - 7_200_000)),
        if (empty) NodeStatusStore.Totals(0, 0, 0) else NodeStatusStore.Totals(now - 2_184_000, 96_000, 3),
        if (empty) DailyMeasurementSummary(0, 0, null) else DailyMeasurementSummary(9, 541_339, 0, 8_100, 96_000), 5_000.0,
        if (empty) emptyList() else listOf(run(ChainChoice.SOLANA, RunOutcome.VERIFIED, "OK", 1, 481_703_185),
            run(ChainChoice.BITCOIN, RunOutcome.NO_NEW_BLOCK, "NO_NEW_CONFIRMED_HEADERS", 2), run(ChainChoice.ETHEREUM, RunOutcome.VERIFIED, "OK", 17, 15_874_176)),
        if (empty) null else "#A7F3D9", "StrongBox", "구글 인증서로 확인됨")

    private fun view(width: Int, height: Int, state: HomeState, tab: Tab = Tab.HOME) = PondView(context).apply {
        this.tab = tab; show(state)
        measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        layout(0, 0, width, height)
    }
    private fun shot(name: String, v: PondView): Bitmap = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { b ->
        v.draw(Canvas(b))
        val dir = File(System.getProperty("pond.shots") ?: return@also).apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun everyScreenDrawsOnCommonPhoneSizes() {
        val full = HomeState.from(input())
        Tab.entries.forEach { shot("${it.name.lowercase()}-9x19", view(1080, 2280, full, it)) }
        shot("home-9x16", view(1080, 1920, full))
        shot("home-first-open", view(1080, 2280, HomeState.from(input(empty = true))))
        shot("home-waiting", view(1080, 2280, HomeState.from(input(ready = ready.copy(charging = false), selected = ChainChoice.BITCOIN))))
        val mismatch = NodeStatusStore.Chain(now, RunOutcome.MISMATCH, "RANK_MAP_SOURCE_MISMATCH", 481_703_185, now - 60_000)
        val b = shot("home-mismatch", view(1080, 2280, HomeState.from(input(solana = mismatch))))
        assertNotEquals(b.getPixel(540, 20), b.getPixel((793 * 1080 / 941f).toInt(), (2280 * 455 / 1640f).toInt()))
    }

    @Test fun rewardAndMemberCountStayMarkedAsPreparing() {
        listOf(input(), input(empty = true)).map(HomeState::from).forEach { assertEquals("준비 중", it.reward); assertEquals("준비 중", it.members) }
    }

    @Test fun greenIsShownOnlyForARecentVerifiedResultUnderRunConditions() {
        assertEquals(Light.GREEN, HomeState.from(input()).selected.light)
        assertEquals("대기 중", HomeState.from(input(ready = ready.copy(wifi = false))).selected.headline)
        fun light(c: NodeStatusStore.Chain) = HomeState.from(input(solana = c)).selected.light
        assertEquals(Light.RED, light(NodeStatusStore.Chain(now, RunOutcome.MISMATCH, "X_MISMATCH", 5, now)))
        assertNotEquals(Light.GREEN, light(NodeStatusStore.Chain(now, RunOutcome.FAILED, "HTTP_STATUS_503", 5, now - 2 * 3_600_000)))
        assertNotEquals(Light.GREEN, HomeState.from(input(empty = true)).selected.light)
    }

    @Test fun numbersAreCutNotRounded() {
        assertEquals("0.999", Numbers.cut3(0.9999)); assertEquals("12.3", Numbers.cut3(12.3)); assertEquals("0", Numbers.cut3(0.0004))
        assertEquals("1.999 KB", Numbers.data(1_999)); assertEquals("00:36:24", Numbers.clock(2_184_000)); assertEquals("27:00:00", Numbers.clock(97_200_000))
    }

    @Test fun powerEstimateUsesMeasuredTimeAndCapacity() {
        // 5000 mAh holds 69.3 kJ: 100 s of processor time (150 J) plus 200 s awake (80 J) is 0.331 %.
        assertEquals("0.331", Numbers.cut3(PowerEstimate.percent(100_000, 200_000, 5_000.0)))
        assertEquals(PowerEstimate.percent(1_000, 0, 4_000.0), PowerEstimate.percent(1_000, 0, null), 0.0)
    }

    @Test fun tapsReachTheRightActions() {
        val got = ArrayList<PondAction>()
        fun tap(tab: Tab, x: Float, y: Float): PondView = view(1080, 2280, HomeState.from(input()), tab).also { v ->
            v.onAction = { got += it }; v.draw(Canvas(Bitmap.createBitmap(1080, 2280, Bitmap.Config.ARGB_8888)))
            v.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, x * 1080 / 941f, y * 2280 / 1640f, 0))
        }
        tap(Tab.HOME, 400f, 480f); tap(Tab.NETWORK, 838f, 450f); tap(Tab.SETTINGS, 400f, 455f); tap(Tab.SETTINGS, 400f, 640f); tap(Tab.SETTINGS, 400f, 820f)
        assertEquals(listOf(PondAction.NextChain, PondAction.Toggle(ChainChoice.SOLANA), PondAction.Auto, PondAction.CheckNow, PondAction.Export), got)
        assertEquals(Tab.INFO, tap(Tab.HOME, 808f, 1530f).tab)
    }

    @Test fun appKeepsToTheAllowedPermissions() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val system = info.requestedPermissions!!.filter { it.startsWith("android.permission.") }.toSet()
        // The last two are added by WorkManager itself so that scheduled checks survive a restart.
        assertEquals(setOf("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "android.permission.WAKE_LOCK", "android.permission.RECEIVE_BOOT_COMPLETED"), system)
    }

    @Test fun softwareKeysAreRefusedOutsideTheEmulatorBuild() = assertFalse(context.resources.getBoolean(R.bool.allow_software_key))

    @Test fun eachChainKeepsItsOwnRecordAndRefusesRollback() {
        fun store(c: ChainChoice) = RecordStore(context, c) { _, _ -> true }
        store(ChainChoice.SOLANA).save(record(100, "solana:mainnet-beta"), byteArrayOf(1), "TEE", 1)
        store(ChainChoice.ETHEREUM).save(record(50, "ethereum-mainnet"), byteArrayOf(1), "TEE", 1)
        assertEquals(100L, store(ChainChoice.SOLANA).read()!!.slot); assertEquals(50L, store(ChainChoice.ETHEREUM).read()!!.slot)
        assertNull(store(ChainChoice.BITCOIN).read())
        assertThrows(IllegalArgumentException::class.java) { store(ChainChoice.SOLANA).save(record(99, "solana:mainnet-beta"), byteArrayOf(1), "TEE", 2) }
    }

    @Test fun ethereumStateStartsPinnedMovesForwardAndSurvivesDamage() {
        val store = EthereumStateStore(context); val start = store.load()
        assertEquals(ethereum.EthereumCheckpoint.SLOT, start.finalizedSlot)
        store.save(start.copy(finalizedSlot = start.finalizedSlot + 32, finalizedRoot = "ab".repeat(32)))
        assertEquals(start.finalizedSlot + 32, store.load().finalizedSlot)
        assertThrows(IllegalArgumentException::class.java) { store.save(start) }
        File(context.filesDir, "ethereum-light-state-v1.txt").writeText("ETHLC1|broken")
        assertEquals(start.finalizedSlot, store.load().finalizedSlot)
    }

    @Test fun solanaListIsReusedOnlyForItsEpochAndOnlyIfIntact() {
        val store = SolanaRankMapStore(context)
        store.save(solana.alpenglow.RankMap(1115, 7, listOf(solana.alpenglow.RankMember(0, "vote", "node", ByteArray(48) { 1 }, 7))))
        assertEquals(7L, store.load(1115)!!.members.single().stake); assertNull(store.load(1116))
        val file = File(context.filesDir, "solana-rank-map-v1.txt"); file.writeText(file.readText().replace("vote", "evil"))
        assertNull(store.load(1115))
    }

    @Test fun cutOffMeasurementLineIsSkippedAndTotalsCarryOn() {
        val store = MeasurementStore(context) { now }
        store.append(run(ChainChoice.SOLANA, RunOutcome.VERIFIED, "OK", 2, 5))
        File(context.filesDir, "measurements").listFiles()!!.single().appendText("{\"start\":1")
        store.append(run(ChainChoice.BITCOIN, RunOutcome.STOPPED, "CHARGER_REMOVED", 1))
        assertEquals(listOf("SOLANA", "BITCOIN"), store.readRecent().map { it.chain })
        assertTrue(MeasurementExporter(context).text().contains("배터리 용량(mAh, 기기 보고)"))
    }

    private fun record(height: Long, chain: String) = object : AttestationRecord {
        override val slot = height; override val blockHash = "h$height"; override val voteSignaturesHash = "v"; override val stakeNumerator = 2L; override val stakeDenominator = 3L
        override val rpcListHash = "r"; override val status = ResultStatus.VERIFIED; override val recordFormatVersion = 1; override val chainIdentifier = chain
        override val adapterName = "t"; override val trustEpoch = 0L; override val trustSnapshotHash = "s"; override val blockHashSource = "t"
        override fun canonicalBytes() = "$height\nh$height\nv\n2/3\nr\nverified\n1\n$chain\nt\n0\ns\nt".toByteArray()
    }
}
