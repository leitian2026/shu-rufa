package com.example.myime

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View

/**
 * 键盘上方的覆盖层:把「会频繁变、但每次只变一小块」的东西从 KeyboardView 里挪出来单独画。
 * 现在这一层画三样:
 *  1. 长按气泡:按下带单字符备选的键时,在键帽上方弹出这个字符的小气泡,时长 = holdMs,
 *     正好在长按触发、字符上屏的那一刻结束;提前松手(当普通键打)就立刻撤掉。
 *  2. 长按备选条:长按带多个备选的键后弹出的那一排字符,滑动换选中项、松手、收起都只重绘这一条。
 *  3. 按键按下的高亮:按下时在键帽上盖一层淡色,松手撤掉(键帽上的字会在高亮上面再画一遍,所以和以前「高亮在字下面」一样)。
 *
 * 单独用一个 View 画(盖在键盘上方,铺满整个键盘盒子,不接收触摸),不放在 KeyboardView 里:
 * 硬件加速下,一个 View 只要有一小块要重绘,整个 View 的 onDraw 就会重新录制一遍(局部刷新只限制屏幕上刷新的范围);
 * KeyboardView 的 onDraw 要把几十个键(阴影、键帽、字)全录一遍,而这一层的 onDraw 只有几个圆角矩形和几个字。
 * 现在一次轻点、气泡动画的每一帧、备选条上滑动,都不再触发键盘本身重新录制;
 * 键盘本身只在布局、主题、大小变了时才重画。
 *
 * 气泡和备选条在键盘上方时(顶排的键)会画到键盘视图外面、盖住候选栏:父布局都关了裁剪,这里按键帽的位置算好范围,
 * 每帧只重绘会到的最大范围,并保证撤掉时擦得干净。
 *
 * 省电:系统把动画关了(时长缩放为 0)或开了省电模式时,气泡不再每帧重绘,直接画成弹完的样子,按下到撤掉之间一帧都不跑。
 */
class BubbleView(context: Context) : View(context) {

    /** 键盘提供:把第 key 个键的字(标签、小字、图标)画到传入的画布上,坐标是键盘自己的坐标。 */
    interface PressHost {
        fun drawPressedLabel(canvas: Canvas, key: Int)
    }

    var pressHost: PressHost? = null

    // ---------------------------------------------------------------- 气泡
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val fm = Paint.FontMetrics()   // 复用:每帧取字体度量不再新建对象
    private val pop = RectF()
    private val dirty = Rect()   // 气泡会到的最大范围(本视图坐标,顶排会是负的)

    private var on = false
    private var keyL = 0f
    private var keyT = 0f
    private var keyR = 0f
    private var keyB = 0f
    private var areaL = 0f
    private var areaR = 0f
    private var label = ""
    private var start = 0L
    private var durMs = 1L
    private var fillColor = 0
    private var textColor = 0

    /** false = 系统关了动画或开了省电模式:气泡直接画成弹完的样子,不跑每帧重绘。每次开始输入时重读一次。 */
    private var animOn = true

    // ---------------------------------------------------------------- 按下高亮
    private val pKey = IntArray(MAX_PRESS) { -1 }   // 槽位里的键序号,-1 = 空
    private val pL = FloatArray(MAX_PRESS)
    private val pT = FloatArray(MAX_PRESS)
    private val pR = FloatArray(MAX_PRESS)
    private val pB = FloatArray(MAX_PRESS)
    private val pOx = FloatArray(MAX_PRESS)   // 键盘坐标 → 本视图坐标的平移
    private val pOy = FloatArray(MAX_PRESS)
    private var pRadius = 0f
    private var pColor = 0
    private var pAlpha = 0
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressRect = RectF()

    // ---------------------------------------------------------------- 备选条
    private var holdOn = false
    private var hOpts: List<String> = emptyList()
    private var hLeft = 0f
    private var hTop = 0f
    private var hCell = 0f
    private var hH = 0f
    private var hSel = 0
    private var hFlip = false
    private var hRadius = 0f
    private var hShadowH = 0f
    private var hBase = 0f
    private var hShadowColor = 0
    private var hFaceColor = 0
    private var hAccent = 0
    private var hOnAccent = 0
    private var hTextColor = 0
    private val holdFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val holdText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val holdRect = RectF()
    private val holdDirty = Rect()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        refreshMotion()
    }

    /**
     * 重新读一次「要不要跑动画」:系统动画时长缩放为 0,或开了省电模式,就不跑。
     * 只在创建时和每次开始输入时调用一次,不在每次按键时读(读设置和省电状态都是跨进程查询)。
     */
    fun refreshMotion() {
        var off = false
        try {
            if (!ValueAnimator.areAnimatorsEnabled()) off = true
            if (!off) {
                val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
                if (scale == 0f) off = true
            }
            if (!off) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && pm.isPowerSaveMode) off = true
            }
        } catch (e: Exception) {
            // 读不到就当没关,照常动画
        }
        animOn = !off
    }

    // ================================================================ 气泡

    /**
     * 开始弹出。键帽 (kl, kt, kr, kb) 和键盘的左右边 (al, ar) 都是本视图的坐标;
     * label 是气泡里的字符;holdMs 是气泡持续的时间。
     */
    fun show(
        kl: Float, kt: Float, kr: Float, kb: Float, al: Float, ar: Float,
        label: String, fillColor: Int, textColor: Int, face: Typeface?, holdMs: Long,
    ) {
        keyL = kl
        keyT = kt
        keyR = kr
        keyB = kb
        areaL = al
        areaR = ar
        this.label = label
        this.fillColor = fillColor
        this.textColor = textColor
        text.typeface = face
        durMs = if (holdMs < 1L) 1L else holdMs
        start = SystemClock.uptimeMillis()
        on = true
        val kh = kb - kt
        val bw = (kr - kl) * 0.9f
        val bh = kh * 0.9f
        val m = kh * 0.05f
        val cx = centerX(bw)
        dirty.set(
            (cx - bw / 2f - m).toInt(),
            (kt - kh * GAP - bh - m).toInt(),
            (cx + bw / 2f + m).toInt() + 1,
            kt.toInt() + 1,
        )
        invalidate(dirty)
    }

    /** 撤掉气泡并把它占过的那一块擦掉。 */
    fun hide() {
        if (!on) return
        on = false
        invalidate(dirty)
    }

    private fun centerX(bw: Float): Float {
        val lo = areaL + bw / 2f
        val hi = if (areaR - bw / 2f > lo) areaR - bw / 2f else lo
        val c = (keyL + keyR) / 2f
        return if (c < lo) lo else if (c > hi) hi else c
    }

    // ================================================================ 按下高亮

    /**
     * 第 key 个键按下:(l, t, r, b) 是要盖高亮的那一块(多段键只有按到的那一段),本视图坐标;
     * (ox, oy) 是键盘坐标到本视图坐标的平移,画字用。只重绘这一个键帽的范围。
     */
    fun pressOn(
        key: Int, l: Float, t: Float, r: Float, b: Float, ox: Float, oy: Float,
        radius: Float, color: Int, alpha: Int,
    ) {
        var slot = -1
        for (s in 0 until MAX_PRESS) {
            if (pKey[s] == key) {
                slot = s
                break
            }
        }
        if (slot < 0) {
            for (s in 0 until MAX_PRESS) {
                if (pKey[s] < 0) {
                    slot = s
                    break
                }
            }
        }
        if (slot < 0) return   // 同时按下的键超过槽位数:多出来的不画高亮,不影响打字
        pKey[slot] = key
        pL[slot] = l
        pT[slot] = t
        pR[slot] = r
        pB[slot] = b
        pOx[slot] = ox
        pOy[slot] = oy
        pRadius = radius
        pColor = color
        pAlpha = alpha
        invalidatePress(slot)
    }

    /** 第 key 个键松手:撤掉高亮并把它占的那一块擦掉。 */
    fun pressOff(key: Int) {
        for (s in 0 until MAX_PRESS) {
            if (pKey[s] == key) {
                pKey[s] = -1
                invalidatePress(s)
                return
            }
        }
    }

    /** 全部撤掉(换布局、换主题、取消触摸)。 */
    fun pressClear() {
        for (s in 0 until MAX_PRESS) {
            if (pKey[s] >= 0) {
                pKey[s] = -1
                invalidatePress(s)
            }
        }
    }

    private fun invalidatePress(s: Int) {
        invalidate((pL[s] - 2f).toInt(), (pT[s] - 2f).toInt(), (pR[s] + 2f).toInt() + 1, (pB[s] + 2f).toInt() + 1)
    }

    // ================================================================ 备选条

    /**
     * 显示备选条。(left, top) 是条的左上角(本视图坐标,顶排会伸到键盘视图外面),cell 是每格宽,h 是条高;
     * flip = 键在右半边,第一个备选在最右(贴着键)。base 是文字基线相对格子中心的偏移。
     */
    fun showHold(
        opts: List<String>, left: Float, top: Float, cell: Float, h: Float, flip: Boolean,
        radius: Float, shadowH: Float, base: Float,
        shadowColor: Int, faceColor: Int, accent: Int, onAccent: Int, textColor: Int,
        face: Typeface?, textSize: Float,
    ) {
        hOpts = opts
        hLeft = left
        hTop = top
        hCell = cell
        hH = h
        hFlip = flip
        hSel = 0
        hRadius = radius
        hShadowH = shadowH
        hBase = base
        hShadowColor = shadowColor
        hFaceColor = faceColor
        hAccent = accent
        hOnAccent = onAccent
        hTextColor = textColor
        holdText.typeface = face
        holdText.textSize = textSize
        holdOn = true
        holdDirty.set(
            left.toInt() - 2,
            top.toInt() - 2,
            (left + cell * opts.size).toInt() + 3,
            (top + h + shadowH).toInt() + 3,
        )
        invalidate(holdDirty)
    }

    /** 选中第 k 个备选(k 是备选的序号,不是格子的位置)。没变就不重绘。 */
    fun setHoldSel(k: Int) {
        if (!holdOn || k == hSel) return
        hSel = k
        invalidate(holdDirty)
    }

    /** 收起备选条,把它占过的范围擦干净。 */
    fun hideHold() {
        if (!holdOn) return
        holdOn = false
        invalidate(holdDirty)
    }

    /**
     * 父布局是 wrap_content 时不占高度:默认的 onMeasure 会取到整屏高度,
     * 把整个键盘盒子撑成全屏(键盘被挤到屏幕顶端)。盒子按键盘实际高度定下来后会再用精确高度测一次。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            0
        }
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        drawPresses(canvas)
        drawHold(canvas)
        drawBubble(canvas)
    }

    private fun drawPresses(canvas: Canvas) {
        for (s in 0 until MAX_PRESS) {
            val key = pKey[s]
            if (key < 0) continue
            pressRect.set(pL[s], pT[s], pR[s], pB[s])
            pressPaint.color = pColor
            pressPaint.alpha = pAlpha
            canvas.drawRoundRect(pressRect, pRadius, pRadius, pressPaint)
            // 高亮盖在字上面了,把字在高亮上面再画一遍,和以前「先高亮、后画字」的效果一样
            val host = pressHost ?: continue
            canvas.save()
            canvas.translate(pOx[s], pOy[s])
            host.drawPressedLabel(canvas, key)
            canvas.restore()
        }
    }

    private fun drawHold(canvas: Canvas) {
        if (!holdOn) return
        val n = hOpts.size
        holdRect.set(hLeft, hTop + hShadowH, hLeft + hCell * n, hTop + hH + hShadowH)
        holdFill.color = hShadowColor
        canvas.drawRoundRect(holdRect, hRadius, hRadius, holdFill)
        holdRect.set(hLeft, hTop, hLeft + hCell * n, hTop + hH)
        holdFill.color = hFaceColor
        canvas.drawRoundRect(holdRect, hRadius, hRadius, holdFill)
        for (j in 0 until n) {
            val k = if (hFlip) n - 1 - j else j
            val cx = hLeft + hCell * (j + 0.5f)
            if (k == hSel) {
                holdRect.set(hLeft + hCell * j, hTop, hLeft + hCell * (j + 1), hTop + hH)
                holdFill.color = hAccent
                canvas.drawRoundRect(holdRect, hRadius, hRadius, holdFill)
                holdText.color = hOnAccent
            } else {
                holdText.color = hTextColor
            }
            canvas.drawText(hOpts[k], cx, hTop + hH / 2f + hBase, holdText)
        }
    }

    /** 前 55% 从键上弹大,后面渐隐,到时间时恰好消失(此刻字符已上屏)。 */
    private fun drawBubble(canvas: Canvas) {
        if (!on) return
        val t: Float
        if (animOn) {
            t = (SystemClock.uptimeMillis() - start).toFloat() / durMs
            if (t >= 1f) {
                on = false
                return
            }
        } else {
            t = STATIC_T   // 不跑动画:一直是弹完、不透明的样子,直到键盘调用 hide()
        }
        val kh = keyB - keyT
        val popT = (t / 0.55f).coerceIn(0f, 1f)
        val ease = 1f - (1f - popT) * (1f - popT)               // 先快后慢地弹出
        val scale = 0.5f + 0.5f * ease
        val alpha = if (t < 0.55f) 1f else 1f - (t - 0.55f) / 0.45f
        val bw = (keyR - keyL) * 0.9f * scale
        val bh = kh * 0.9f * scale
        val cx = centerX(bw)
        val bottom = keyT - kh * GAP * ease          // 间距也按键高算,键盘高矮变了比例不变
        val top = bottom - bh
        pop.set(cx - bw / 2f, top, cx + bw / 2f, top + bh)
        val a = (alpha * 255).toInt().coerceIn(0, 255)
        fill.color = fillColor
        fill.alpha = a
        val cr = minOf(bw, bh) * CORNER
        canvas.drawRoundRect(pop, cr, cr, fill)
        text.color = textColor
        text.alpha = a
        text.textSize = minOf(bw, bh) * TEXT   // 字号跟气泡大小走,键盘调大调小时和气泡保持同一比例
        text.getFontMetrics(fm)
        canvas.drawText(label, pop.centerX(), pop.centerY() - (fm.ascent + fm.descent) / 2f, text)
        // 跟随屏幕刷新率(60/90/120Hz):每个 vsync 重绘一次,只重绘气泡那一小块;不跑动画时一帧都不排
        if (animOn) postInvalidateOnAnimation(dirty.left, dirty.top, dirty.right, dirty.bottom)
    }

    private companion object {
        const val GAP = 0.09f      // 气泡离键帽的间距 / 键高
        const val CORNER = 0.25f   // 圆角 / 气泡短边
        const val TEXT = 0.66f     // 字号 / 气泡短边
        const val STATIC_T = 0.55f // 不跑动画时画的那一刻:刚好弹完、还没开始渐隐
        const val MAX_PRESS = 10   // 同时能画高亮的键数(同时按下的手指数)
    }
}
