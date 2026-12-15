package org.publicphoneverifier.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

internal sealed interface PondAction {
    data object NextChain : PondAction
    data class Show(val chain: ChainChoice) : PondAction
    data class Toggle(val chain: ChainChoice) : PondAction
    data object Auto : PondAction
    data object CheckNow : PondAction
    data object Export : PondAction
    data object Sample : PondAction
    data object BitcoinSources : PondAction
}

internal enum class Tab(val label: String) { HOME("홈"), NETWORK("네트워크"), SETTINGS("설정"), INFO("정보") }

/**
 * Draws the whole screen from the 941 x 1640 design so it always fits one phone screen without scrolling.
 * Widths and text follow the screen width; spare height is spread evenly between the rows.
 */
@SuppressLint("ViewConstructor")
internal class PondView(context: Context) : View(context) {
    var onAction: (PondAction) -> Unit = {}
    var tab = Tab.HOME
        set(value) { field = value; describe(); invalidate() }
    /** Result line of the sample part; empty until the owner tries it. */
    var sample = ""
        set(value) { field = value; invalidate() }
    private var state: HomeState? = null
    private val hits = ArrayList<Pair<RectF, () -> Unit>>()
    private var s = 1f
    private var sy = 1f
    private var ox = 0f
    private var oy = 0f
    private lateinit var c: Canvas
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val type = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    fun show(next: HomeState) { if (next != state) { state = next; describe(); invalidate() } }

    private fun describe() {
        val h = state ?: return
        contentDescription = "폰드 ${tab.label}. ${h.selected.chain.label} ${h.selected.headline}. ${h.selected.detail} 배터리 ${h.battery}, 온도 ${h.temperature}, 검증 기록 ${h.verified}"
    }

    override fun onDraw(canvas: Canvas) {
        c = canvas
        hits.clear()
        canvas.drawColor(BACK)
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0 || h <= 0) return
        s = minOf(w / DESIGN_W, h / DESIGN_H)
        sy = h / DESIGN_H
        ox = paddingLeft + (w - DESIGN_W * s) / 2
        oy = paddingTop.toFloat()
        val now = state ?: return
        header(now)
        when (tab) { Tab.HOME -> home(now); Tab.NETWORK -> network(now); Tab.SETTINGS -> settings(now); Tab.INFO -> info(now) }
        navigation()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) hits.lastOrNull { it.first.contains(event.x, event.y) }?.let { performClick(); it.second() }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    // ---- screens ----

    private fun header(h: HomeState) {
        logo(45f, 24f)
        gradient(168f, 36f, 425f, 100f)
        text("POND", 166f, 68f, 84f, 0, true, shader = true, max = 262f)
        text("휴대폰 노드 검증자", 438f, 137f, 36f, INK, true, END, 296f)
        text("모바일 검증 · 증거 확인 · 네트워크 연결", 37f, 190f, 25f, SOFT, max = 404f)
        card(468f, 42f, 920f, 220f, 44f)
        badge(h.selected.chain, 552f, 131f, 46f)
        divider(630f, 76f, 182f)
        text("내 노드 보상", 660f, 82f, 28f, INK, true, max = 240f)
        text(h.reward, 658f, 135f, 48f, PURPLE, true, max = 240f)
        text("누적 적립량", 662f, 185f, 26f, SOFT, max = 240f)
    }

    private fun home(h: HomeState) {
        card(24f, 247f, 918f, 351f, 36f, TINT)
        phoneIcon(91f, 298f, 1f)
        text(h.phone, 150f, 282f, 30f, INK, true, max = 245f)
        text("모바일 노드", 150f, 319f, 25f, SOFT)
        divider(410f, 266f, 334f)
        calendarIcon(465f, 298f)
        text(h.date, 500f, 298f, 28f, SOFT, max = 205f)
        divider(719f, 266f, 334f)
        clockIcon(775f, 298f, 19f)
        text(h.time, 808f, 298f, 28f, SOFT, max = 95f)

        card(24f, 375f, 918f, 738f, 36f)
        val row = h.selected
        tap(24f, 375f, 918f, 590f) { onAction(PondAction.NextChain) }
        badge(row.chain, 137f, 485f, 64f)
        divider(234f, 405f, 556f)
        text(row.chain.title, 258f, 424f, 48f, INK, true, max = 420f)
        gradient(258f, 460f, 600f, 516f)
        text(row.headline, 256f, 488f, 54f, 0, true, shader = true, max = 430f)
        text(row.detail, 260f, 545f, 25f, SOFT, max = 430f)
        ring(793f, 488f, row.light)
        rule(34f, 908f, 590f)
        thermometerIcon(89f, 648f)
        text("온도", 119f, 634f, 24f, INK)
        text(h.temperature, 119f, 681f, 38f, INK, true, max = 100f)
        divider(237f, 620f, 714f)
        batteryIcon(288f, 654f, h.battery.removeSuffix("%").toIntOrNull() ?: 0)
        text("배터리", 326f, 634f, 24f, INK)
        text(h.battery, 326f, 681f, 38f, INK, true, max = 112f)
        divider(449f, 620f, 714f)
        boltIcon(503f, 645f)
        text("전력 사용", 585f, 631f, 24f, INK, align = MID)
        text(h.power, 595f, 671f, 31f, INK, true, MID, 138f)
        text("(오늘 추정)", 587f, 707f, 23f, SOFT, align = MID)
        divider(682f, 620f, 714f)
        clockIcon(737f, 637f, 20f)
        text("실행 시간", 819f, 631f, 24f, INK, align = MID)
        text(h.runTime, 817f, 671f, 33f, INK, true, MID, 180f)
        text("(누적)", 812f, 707f, 23f, SOFT, align = MID)

        card(24f, 760f, 918f, 893f, 36f)
        peopleIcon(111f, 822f)
        text("참여 노드 수", 178f, 797f, 27f, INK, true)
        text(h.members, 178f, 843f, 40f, INK, true, max = 270f)
        divider(468f, 788f, 864f)
        phoneIcon(572f, 824f, 1.25f)
        text("내 노드 번호", 643f, 797f, 27f, INK, true)
        text(h.nodeNumber, 643f, 843f, 40f, INK, true, max = 255f)

        card(24f, 917f, 918f, 1084f, 36f)
        calendarIcon(75f, 951f)
        text("노드 참여 정보", 113f, 950f, 33f, INK, true)
        rule(54f, 889f, 979f)
        column("참여 시작", h.joinedAt, 216f, 290f); divider(392f, 1006f, 1058f)
        column("총 참여 시간", h.joinedFor, 532f, 240f); divider(663f, 1006f, 1058f)
        column("검증 기록", h.verified, 789f, 220f)

        card(24f, 1107f, 918f, 1421f, 36f)
        listIcon(75f, 1142f)
        text("최근 기록", 113f, 1142f, 33f, INK, true)
        listOf(1173f, 1252f, 1334f).forEachIndexed { i, top ->
            rule(54f, 889f, top)
            val item = h.recent.getOrNull(i)
            if (item != null) {
                dot(76f, top + 30f, item.light)
                text(item.title, 113f, top + 26f, 27f, INK, true, max = 560f)
                text(item.detail, 113f, top + 56f, 23f, SOFT, max = 770f)
                text(item.time, 890f, top + 30f, 24f, SOFT, align = END, max = 200f)
            } else if (i == 0) text("아직 기록이 없습니다. 첫 확인이 끝나면 여기에 나옵니다.", 113f, top + 40f, 25f, SOFT, max = 770f)
        }
    }

    private fun column(label: String, value: String, x: Float, max: Float) {
        text(label, x, 1004f, 24f, INK, align = MID)
        text(value, x, 1045f, 32f, INK, true, MID, max)
    }

    private fun network(h: HomeState) {
        title("네트워크", "누르면 홈에 크게 보입니다. 오른쪽 스위치로 켜고 끕니다.")
        h.chains.forEachIndexed { i, row ->
            val top = 375f + i * 262f
            card(24f, top, 918f, top + 238f, 36f)
            tap(24f, top, 740f, top + 238f) { onAction(PondAction.Show(row.chain)); tab = Tab.HOME }
            badge(row.chain, 112f, top + 84f, 50f)
            text(row.chain.title, 192f, top + 56f, 42f, INK, true, max = 480f)
            dot(204f, top + 112f, row.light)
            text(row.headline, 230f, top + 112f, 32f, PURPLE, true, max = 460f)
            rule(54f, 889f, top + 160f)
            text(row.detail, 60f, top + 199f, 26f, SOFT, max = 610f)
            text(row.time, 889f, top + 199f, 24f, SOFT, align = END)
            switch(838f, top + 84f, row.on)
            tap(745f, top, 918f, top + 160f) { onAction(PondAction.Toggle(row.chain)) }
        }
        card(24f, 1161f, 918f, 1421f, 36f, TINT)
        badge("부품", 0xFFB48CF5.toInt(), 0xFF7427DD.toInt(), 106f, 1243f, 46f)
        text("기기 기록 견본", 180f, 1216f, 36f, INK, true, max = 480f)
        text("산업용 부품을 끼워 보는 시험입니다.", 180f, 1268f, 25f, SOFT, max = 480f)
        fill.shader = null; fill.color = PURPLE
        c.drawRoundRect(box(706f, 1212f, 882f, 1274f), 31 * s, 31 * s, fill)
        text("시험하기", 794f, 1243f, 29f, Color.WHITE, true, MID)
        rule(54f, 889f, 1322f)
        text(sample.ifEmpty { "지어낸 기록으로 휴대폰 안에서만 돌립니다. 검증 기록에는 들어가지 않습니다." }, 60f, 1371f, 26f, SOFT, max = 822f)
        tap(24f, 1161f, 918f, 1421f) { onAction(PondAction.Sample) }
    }

    private fun settings(h: HomeState) {
        title("설정", "충전 중이고 와이파이일 때만 일합니다.")
        card(24f, 375f, 918f, 535f, 36f)
        text("자동 검증", 60f, 428f, 36f, INK, true)
        text(if (h.auto) "약 15분마다 스스로 확인합니다." else "꺼져 있습니다.", 60f, 482f, 26f, SOFT, max = 620f)
        switch(838f, 455f, h.auto)
        tap(24f, 375f, 918f, 535f) { onAction(PondAction.Auto) }
        item(559f, "지금 확인", "켜 둔 체인을 바로 한 번 확인합니다.") { onAction(PondAction.CheckNow) }
        item(743f, "측정 기록 내보내기", "배터리·온도·통신량과 서명 기록을 파일로 만듭니다.") { onAction(PondAction.Export) }
        item(927f, "비트코인 출처 바꾸기", "공개 서버 두 곳의 주소를 바꿉니다.") { onAction(PondAction.BitcoinSources) }
        card(24f, 1111f, 918f, 1421f, 36f, TINT)
        text("안전 장치", 60f, 1156f, 30f, INK, true)
        listOf("40°C가 되면 바로 멈춥니다.", "한 번에 5분을 넘기지 않습니다.", "충전기나 와이파이가 빠지면 멈춥니다.",
            "배터리가 15% 이하면 시작하지 않습니다.", "기록은 휴대폰에만 있고 7일 뒤 지워집니다.").forEachIndexed { i, t ->
            dot(74f, 1209f + i * 43f, Light.GREEN, 7f); text(t, 98f, 1209f + i * 43f, 26f, SOFT, max = 790f)
        }
    }

    private fun item(top: Float, name: String, detail: String, action: () -> Unit) {
        card(24f, top, 918f, top + 160f, 36f)
        text(name, 60f, top + 53f, 36f, INK, true, max = 760f)
        text(detail, 60f, top + 107f, 26f, SOFT, max = 760f)
        stroke(PURPLE, 6f); val x = px(862f); val y = py(top + 80f)
        c.drawPath(Path().apply { moveTo(x - 9 * s, y - 18 * s); lineTo(x + 9 * s, y); lineTo(x - 9 * s, y + 18 * s) }, line)
        tap(24f, top, 918f, top + 160f, action)
    }

    private fun info(h: HomeState) {
        title("정보", "공개 체인의 증거를 휴대폰에서 직접 확인하는 앱입니다.")
        card(24f, 375f, 918f, 1087f, 36f)
        val rows = listOf("버전" to h.version, "내 노드 번호" to h.nodeNumber, "서명 열쇠" to h.keyKind, "키 증명" to h.keyProof,
            "오늘 확인" to h.todayRuns, "오늘 받은 양" to h.todayBytes, "오늘 전력(추정)" to h.power, "누적 검증 기록" to h.verified)
        rows.forEachIndexed { i, (name, value) ->
            val y = 419f + i * 89f
            text(name, 60f, y, 29f, SOFT, max = 300f)
            text(value, 882f, y, 31f, INK, true, END, 520f)
            if (i < rows.lastIndex) rule(54f, 889f, y + 44f)
        }
        card(24f, 1111f, 918f, 1421f, 36f, TINT)
        text("알아 두세요", 60f, 1156f, 30f, INK, true)
        listOf("블록을 만들거나 투표하지 않고, 확인만 합니다.", "보상과 참여 노드 수는 준비 중입니다.", "전력은 계산으로 추정한 값입니다.",
            "솔라나 명단은 세 서버 대조이며 체인 증명은 아닙니다.", "폰드는 어떤 정보도 우리 서버로 보내지 않습니다.").forEachIndexed { i, t ->
            dot(74f, 1209f + i * 43f, Light.BLUE, 7f); text(t, 98f, 1209f + i * 43f, 26f, SOFT, max = 790f)
        }
    }

    private fun title(name: String, detail: String) {
        text(name, 40f, 280f, 46f, INK, true)
        text(detail, 40f, 331f, 26f, SOFT, max = 860f)
    }

    private fun navigation() {
        card(6f, 1446f, 936f, 1613f, 46f)
        Tab.entries.forEachIndexed { i, t ->
            val x = 141f + i * 222.5f
            val color = if (t == tab) PURPLE else MUTED
            when (t) { Tab.HOME -> homeIcon(x, 1496f, color); Tab.NETWORK -> layersIcon(x, 1498f, color); Tab.SETTINGS -> gearIcon(x, 1498f, color); Tab.INFO -> infoIcon(x, 1498f, color) }
            text(t.label, x, 1558f, 33f, color, true, MID)
            if (t == tab) { fill.shader = null; fill.color = PURPLE; c.drawRoundRect(box(x - 68f, 1582f, x + 68f, 1590f), 4 * s, 4 * s, fill) }
            tap(x - 111f, 1446f, x + 111f, 1640f) { tab = t }
        }
    }

    // ---- drawing helpers; x and sizes use the width scale, y positions the height scale ----

    private fun px(x: Float) = ox + x * s
    private fun py(y: Float) = oy + y * sy
    private fun box(l: Float, t: Float, r: Float, b: Float) = RectF(px(l), py(t), px(r), py(b))
    private fun tap(l: Float, t: Float, r: Float, b: Float, action: () -> Unit) { hits += box(l, t, r, b) to action }

    private fun card(l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int = Color.WHITE) {
        val area = box(l, t, r, b)
        fill.shader = null
        for (i in 5 downTo 1) { // soft shadow drawn by hand: shape shadows are not hardware accelerated before Android 9
            fill.color = Color.argb(9, 98, 60, 190); val g = i * 1.8f * s
            c.drawRoundRect(RectF(area.left - g / 2, area.top, area.right + g / 2, area.bottom + g * 1.4f), radius * s + g, radius * s + g, fill)
        }
        fill.color = color; c.drawRoundRect(area, radius * s, radius * s, fill)
        line.shader = null; line.color = EDGE; line.strokeWidth = 1.5f * s; c.drawRoundRect(area, radius * s, radius * s, line)
    }
    private fun divider(x: Float, t: Float, b: Float) { stroke(DIVIDE, 1.6f); c.drawLine(px(x), py(t), px(x), py(b), line) }
    private fun rule(l: Float, r: Float, y: Float) { stroke(EDGE, 1.6f); c.drawLine(px(l), py(y), px(r), py(y), line) }
    private fun stroke(color: Int, width: Float) { line.shader = null; line.color = color; line.strokeWidth = width * s }

    private var textShader: Shader? = null
    private fun gradient(l: Float, t: Float, r: Float, b: Float) {
        textShader = LinearGradient(px(l), py(t), px(r), py(b), intArrayOf(0xFF3F0A96.toInt(), 0xFF7A2BE2.toInt()), null, Shader.TileMode.CLAMP)
    }

    /** y is the middle of the letters. Text that is too wide shrinks instead of being cut off. */
    private fun text(value: String, x: Float, y: Float, size: Float, color: Int, strong: Boolean = false, align: Paint.Align = Paint.Align.LEFT,
                     max: Float = 860f, shader: Boolean = false) {
        type.typeface = if (strong) bold else Typeface.DEFAULT
        type.textAlign = align
        type.textSize = size * s
        val wide = type.measureText(value)
        if (wide > max * s) type.textSize = size * s * max * s / wide
        type.shader = if (shader) textShader else null
        type.color = if (shader) Color.BLACK else color
        c.drawText(value, px(x), py(y) + type.textSize * 0.35f, type)
    }

    private fun logo(x: Float, y: Float) {
        val top = py(y); val l = px(x)
        line.shader = LinearGradient(l, top, l + 80 * s, top + 120 * s, intArrayOf(0xFFCF9BFF.toInt(), 0xFF6A1FDB.toInt()), null, Shader.TileMode.CLAMP)
        line.strokeWidth = 27f * s
        c.drawPath(Path().apply {
            moveTo(l + 14 * s, top + 100 * s); lineTo(l + 14 * s, top + 50 * s)
            arcTo(RectF(l + 14 * s, top + 13 * s, l + 86 * s, top + 85 * s), 180f, 270f, false)
        }, line)
        line.shader = null
    }

    /** Neutral chain marks of our own; official chain logos are not copied. */
    private fun badge(chain: ChainChoice, x: Float, y: Float, r: Float) {
        val (from, to, label) = when (chain) {
            ChainChoice.SOLANA -> Triple(0xFF35D6BE.toInt(), 0xFF9A35F0.toInt(), "SOL")
            ChainChoice.BITCOIN -> Triple(0xFFFFB54A.toInt(), 0xFFF07A13.toInt(), "BTC")
            ChainChoice.ETHEREUM -> Triple(0xFF8FA6FF.toInt(), 0xFF4254C8.toInt(), "ETH")
        }
        badge(label, from, to, x, y, r)
    }

    private fun badge(label: String, from: Int, to: Int, x: Float, y: Float, r: Float) {
        val cx = px(x); val cy = py(y); val q = r * s
        fill.color = Color.WHITE
        fill.shader = LinearGradient(cx - q, cy - q, cx + q, cy + q, from, to, Shader.TileMode.CLAMP)
        c.drawRoundRect(RectF(cx - q, cy - q, cx + q, cy + q), q * .62f, q * .62f, fill)
        fill.shader = null
        text(label, x, y, r * .74f, Color.WHITE, true, MID, r * 1.7f)
    }

    private fun color(light: Light) = when (light) { Light.GREEN -> GREEN; Light.BLUE -> 0xFF3F7BFF.toInt(); Light.GRAY -> 0xFFA9A3C4.toInt(); Light.RED -> 0xFFE5394B.toInt() }
    private fun dot(x: Float, y: Float, light: Light, r: Float = 13f) { fill.shader = null; fill.color = color(light); c.drawCircle(px(x), py(y), r * s, fill) }

    private fun ring(x: Float, y: Float, light: Light) {
        val cx = px(x); val cy = py(y)
        fill.shader = null; fill.color = 0xFFEDE4FC.toInt(); c.drawCircle(cx, cy, 87 * s, fill)
        fill.shader = LinearGradient(cx - 77 * s, cy - 77 * s, cx + 77 * s, cy + 77 * s, 0xFFC2A0FA.toInt(), 0xFF8D5BEE.toInt(), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, 77 * s, fill); fill.shader = null
        fill.color = Color.WHITE; c.drawCircle(cx, cy, 57 * s, fill)
        fill.color = color(light); c.drawCircle(cx, cy, 40 * s, fill)
        stroke(Color.WHITE, 8f)
        when (light) {
            Light.GREEN -> c.drawPath(Path().apply { moveTo(cx - 17 * s, cy + 1 * s); lineTo(cx - 5 * s, cy + 13 * s); lineTo(cx + 18 * s, cy - 12 * s) }, line)
            Light.RED -> { c.drawLine(cx, cy - 17 * s, cx, cy + 4 * s, line); c.drawPoint(cx, cy + 18 * s, line) }
            Light.BLUE -> c.drawArc(RectF(cx - 16 * s, cy - 16 * s, cx + 16 * s, cy + 16 * s), -60f, 280f, false, line)
            Light.GRAY -> { c.drawLine(cx - 9 * s, cy - 13 * s, cx - 9 * s, cy + 13 * s, line); c.drawLine(cx + 9 * s, cy - 13 * s, cx + 9 * s, cy + 13 * s, line) }
        }
    }

    private fun switch(x: Float, y: Float, on: Boolean) {
        val cx = px(x); val cy = py(y)
        fill.shader = null; fill.color = if (on) PURPLE else 0xFFD3CDE6.toInt()
        c.drawRoundRect(RectF(cx - 50 * s, cy - 28 * s, cx + 50 * s, cy + 28 * s), 28 * s, 28 * s, fill)
        fill.color = Color.WHITE; c.drawCircle(cx + (if (on) 22 else -22) * s, cy, 21 * s, fill)
    }

    private fun icon(x: Float, y: Float, color: Int = PURPLE, width: Float = 4.5f, draw: (Float, Float) -> Unit) { stroke(color, width); draw(px(x), py(y)) }
    private fun seg(x: Float, y: Float, vararg p: Float) { for (i in p.indices step 4) c.drawLine(x + p[i] * s, y + p[i + 1] * s, x + p[i + 2] * s, y + p[i + 3] * s, line) }
    private fun frame(x: Float, y: Float, l: Float, t: Float, r: Float, b: Float, q: Float, p: Paint = line) = c.drawRoundRect(RectF(x + l * s, y + t * s, x + r * s, y + b * s), q * s, q * s, p)
    private fun shape(x: Float, y: Float, vararg p: Float) = Path().apply {
        moveTo(x + p[0] * s, y + p[1] * s); for (i in 2 until p.size step 2) lineTo(x + p[i] * s, y + p[i + 1] * s); close()
    }

    private fun phoneIcon(x: Float, y: Float, k: Float) {
        val cx = px(x); val cy = py(y); fill.shader = null; fill.color = PURPLE
        frame(cx, cy, -21 * k, -30 * k, 21 * k, 30 * k, 7 * k, fill)
        fill.color = Color.WHITE; frame(cx, cy, -15 * k, -23 * k, 15 * k, 16 * k, 3 * k, fill); c.drawCircle(cx, cy + 23 * k * s, 3.2f * k * s, fill)
    }
    private fun calendarIcon(x: Float, y: Float) = icon(x, y) { a, b -> frame(a, b, -18f, -15f, 18f, 18f, 6f); seg(a, b, -18f, -4f, 18f, -4f, -9f, -20f, -9f, -12f, 9f, -20f, 9f, -12f, -8f, 7f, -5f, 7f) }
    private fun clockIcon(x: Float, y: Float, r: Float) = icon(x, y) { a, b -> c.drawCircle(a, b, r * s, line); seg(a, b, 0f, -r * .55f, 0f, 0f, 0f, 0f, r * .45f, r * .3f) }
    private fun listIcon(x: Float, y: Float) = icon(x, y) { a, b -> frame(a, b, -18f, -18f, 18f, 18f, 6f); seg(a, b, -9f, -8f, 9f, -8f, -9f, 0f, 9f, 0f, -9f, 8f, 3f, 8f) }
    private fun thermometerIcon(x: Float, y: Float) = icon(x, y) { a, b ->
        c.drawPath(Path().apply { moveTo(a - 8 * s, b + 4 * s); lineTo(a - 8 * s, b - 20 * s); arcTo(RectF(a - 8 * s, b - 29 * s, a + 8 * s, b - 13 * s), 180f, 180f, false); lineTo(a + 8 * s, b + 4 * s)
            arcTo(RectF(a - 16 * s, b + 1 * s, a + 16 * s, b + 33 * s), -55f, 290f, false); close() }, line)
        fill.shader = null; fill.color = PURPLE; c.drawCircle(a, b + 17 * s, 8 * s, fill); seg(a, b, 0f, 14f, 0f, -10f)
    }
    private fun batteryIcon(x: Float, y: Float, percent: Int) = icon(x, y, GREEN, 5f) { a, b ->
        frame(a, b, -18f, -26f, 18f, 30f, 6f); fill.shader = null; fill.color = GREEN; frame(a, b, -7f, -34f, 7f, -28f, 2f, fill)
        if (percent > 0) frame(a, b, -11f, 23f - 42f * percent.coerceIn(5, 100) / 100f, 11f, 23f, 2f, fill)
    }
    private fun boltIcon(x: Float, y: Float) = icon(x, y) { a, b -> c.drawPath(shape(a, b, 12f, -27f, -18f, 6f, -2f, 6f, -10f, 28f, 20f, -7f, 4f, -7f), line) }
    private fun peopleIcon(x: Float, y: Float) {
        val a = px(x); val b = py(y); fill.shader = null
        fun person(dx: Float, dy: Float, r: Float, color: Int) {
            fill.color = color; c.drawCircle(a + dx * s, b + dy * s, r * s, fill)
            c.drawPath(Path().apply { addRoundRect(RectF(a + (dx - r * 1.75f) * s, b + (dy + r * 1.3f) * s, a + (dx + r * 1.75f) * s, b + 29 * s), floatArrayOf(r * 1.5f * s, r * 1.5f * s, r * 1.5f * s, r * 1.5f * s, 5 * s, 5 * s, 5 * s, 5 * s), Path.Direction.CW) }, fill)
        }
        person(-29f, -10f, 11f, 0xFFB48CF5.toInt()); person(29f, -10f, 11f, 0xFFB48CF5.toInt()); person(0f, -14f, 15f, PURPLE)
    }
    private fun homeIcon(x: Float, y: Float, color: Int) {
        val a = px(x); val b = py(y); fill.shader = null; fill.color = color
        c.drawPath(Path().apply { fillType = Path.FillType.EVEN_ODD; addPath(shape(a, b, 0f, -28f, 32f, -4f, 32f, 26f, 11f, 26f, 11f, 6f, -11f, 6f, -11f, 26f, -32f, 26f, -32f, -4f)) }, fill)
    }
    private fun layersIcon(x: Float, y: Float, color: Int) = icon(x, y, color) { a, b ->
        c.drawPath(shape(a, b, 0f, -28f, 30f, -13f, 0f, 2f, -30f, -13f), line); seg(a, b, -30f, 0f, 0f, 15f, 0f, 15f, 30f, 0f, -30f, 13f, 0f, 28f, 0f, 28f, 30f, 13f)
    }
    private fun gearIcon(x: Float, y: Float, color: Int) = icon(x, y, color) { a, b ->
        c.drawPath(Path().apply {
            for (i in 0 until 32) {
                val r = if (i % 4 < 2) 30f else 23f; val angle = Math.toRadians(i * 11.25 - 5.6)
                val u = a + (r * Math.cos(angle)).toFloat() * s; val v = b + (r * Math.sin(angle)).toFloat() * s
                if (i == 0) moveTo(u, v) else lineTo(u, v)
            }
            close()
        }, line); c.drawCircle(a, b, 9 * s, line)
    }
    private fun infoIcon(x: Float, y: Float, color: Int) = icon(x, y, color) { a, b -> c.drawCircle(a, b, 28 * s, line); seg(a, b, 0f, -1f, 0f, 14f); c.drawPoint(a, b - 12 * s, line) }

    companion object {
        const val DESIGN_W = 941f
        const val DESIGN_H = 1640f
        private val MID = Paint.Align.CENTER
        private val END = Paint.Align.RIGHT
        private const val BACK = 0xFFFCFAFF.toInt()
        private const val TINT = 0xFFF6F1FE.toInt()
        private const val EDGE = 0xFFE9E1F8.toInt()
        private const val DIVIDE = 0xFFB5A8DC.toInt()
        private const val INK = 0xFF150F4C.toInt()
        private const val SOFT = 0xFF4C4579.toInt()
        private const val MUTED = 0xFF6B6596.toInt()
        private const val PURPLE = 0xFF7427DD.toInt()
        private const val GREEN = 0xFF3ED321.toInt()
    }
}
