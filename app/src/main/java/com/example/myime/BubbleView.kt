package com.example.myime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View

/**
 * 长按气泡:按下带单字符备选的键时,在键帽上方弹出这个字符的小气泡,时长 = holdMs,
 * 正好在长按触发、字符上屏的那一刻结束;提前松手(当普通键打)就立刻撤掉。
 *
 * 单独用一个 View 画(盖在键盘上方,铺满整个键盘盒子,不接收触摸),不放在 KeyboardView 里:
 * 硬件加速下,一个 View 只要有一小块要重绘,整个 View 的 onDraw 就会重新录制一遍(局部刷新只限制屏幕上刷新的范围);
 * 以前气泡的每一帧动画都让整个键盘的几十个键(阴影、键帽、字)重新录制,一次轻点要录十几遍。
 * 现在气泡动画的每一帧只录这一个气泡,键盘本身一次按键只在按下和松开各录一遍。
 *
 * 气泡在键盘上方时(顶排的键)会画到键盘视图外面、盖住候选栏:父布局都关了裁剪,这里按键帽的位置算好范围,
 * 每帧只重绘气泡会到的最大范围,并保证撤掉时擦得干净。
 */
class BubbleView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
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

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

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

    /** 前 55% 从键上弹大,后面渐隐,到时间时恰好消失(此刻字符已上屏)。 */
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
        if (!on) return
        val t = (SystemClock.uptimeMillis() - start).toFloat() / durMs
        if (t >= 1f) {
            on = false
            return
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
        val fm = text.fontMetrics
        canvas.drawText(label, pop.centerX(), pop.centerY() - (fm.ascent + fm.descent) / 2f, text)
        // 跟随屏幕刷新率(60/90/120Hz):每个 vsync 重绘一次,只重绘气泡那一小块
        postInvalidateOnAnimation(dirty.left, dirty.top, dirty.right, dirty.bottom)
    }

    private companion object {
        const val GAP = 0.09f      // 气泡离键帽的间距 / 键高
        const val CORNER = 0.25f   // 圆角 / 气泡短边
        const val TEXT = 0.66f     // 字号 / 气泡短边
    }
}
