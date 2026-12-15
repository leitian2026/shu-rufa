package com.example.myime

import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.util.concurrent.Executors

private val NO_INTS = IntArray(0)

class MyImeService : InputMethodService(), KeyboardView.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()   // 候选查询:只做计算,不碰磁盘
    // 诊断日志默认关闭(不取时间、不拼字符串、不写日志)。打开方式二选一:
    //  1. 应用首页的「调试日志」开关(下次键盘弹出时生效);
    //  2. adb shell setprop log.tag.MyIme DEBUG,再重启输入法。
    @Volatile
    private var diag = false

    private fun refreshDiag() {
        diag = android.util.Log.isLoggable("MyIme", android.util.Log.DEBUG) || DictConfig.debugLog(applicationContext)
    }

    // ---- 「键盘为什么弹出来」诊断:下面这几个变量和三个函数,只在 diag 为真(调试日志开着)时才会被碰到。
    //      开关关了就一行都不跑:不读 EditorInfo 的细节、不取时间、不拼字符串、不写日志。
    private var lastShowReqAt = 0L      // 最近一次系统要求弹键盘的时间
    private var lastShowReqFlags = -1   // 那次要求的标志:0=隐式(焦点落到输入框自动弹)、1=应用显式要求、3=强制
    private var lastShowAt = 0L         // 最近一次 onStartInputView 的时间

    /** 系统(应用)要求显示键盘时调用,在 onStartInputView 之前。flags 能区分是应用主动要的还是焦点自动弹的。 */
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        if (edgeAutoShowBlocked()) return false
        val r = super.onShowInputRequested(flags, configChange)
        if (diag) {
            lastShowReqAt = SystemClock.elapsedRealtime()
            lastShowReqFlags = flags
            AppLog.d("MyIme", "showRequested " + showFlagsName(flags) + " configChange=$configChange accepted=$r")
        }
        return r
    }

    // ---- 压住 Edge 点收藏夹时「弹一下又收起」的键盘(日志实测:所有输入法都会这样,是 Edge 自己的行为)。
    //      Edge 的序列:历史搜索框(文本、回车键=搜索)拿到焦点并要求弹键盘 → 几毫秒后又要求一次,
    //      此时焦点已转到不能输入的容器(inputType=0) → 约 1 秒后 Edge 自己收起。
    //      做法:Edge 里这种搜索框要求弹键盘时先不弹,等 EDGE_WAIT_MS;这段时间里焦点转成「不能输入」就取消(键盘不弹);
    //      没转走(是你自己点了搜索框)就补弹,只晚 EDGE_WAIT_MS。Edge 里 inputType=0 的弹出请求一律不弹。
    //      省电:没有定时轮询、没有额外线程;只在 Edge 里这种搜索框要求弹键盘时排一个 120 毫秒的主线程回调,
    //      别的应用只多一次包名比较;开关关了连这个比较都不做。
    @Volatile private var edgeAllowUntil = 0L   // 补弹键盘时放行一小段时间,避免补弹的请求又被自己拦下

    private val edgeShowLater = Runnable {
        val e = currentInputEditorInfo
        if (e != null && isEdgeSearchField(e) && !isInputViewShown) {
            edgeAllowUntil = SystemClock.elapsedRealtime() + EDGE_ALLOW_MS
            if (diag) AppLog.d("MyIme", "edgeFilter: ${EDGE_WAIT_MS}ms 内焦点没转走,补弹键盘")
            requestShowSelf(0)
        } else if (diag) {
            AppLog.d("MyIme", "edgeFilter: 焦点已转走,这次不弹键盘")
        }
    }

    private fun isEdgePkg(p: String?): Boolean = p != null && (p == "com.microsoft.emmx" || p.startsWith("com.microsoft.emmx."))

    /** Edge 里的原生搜索框:普通文本、回车键是「搜索」(网页里的输入区域回车键不是搜索,不会命中)。 */
    private fun isEdgeSearchField(e: EditorInfo): Boolean =
        isEdgePkg(e.packageName) &&
            (e.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            (e.imeOptions and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEARCH

    // 下载 / 历史记录 / 收藏夹页面顶部的搜索框:页面一打开就自动对焦、要求弹键盘,约 2 秒后 Edge 又自己收起。
    // 这类框的第一次弹出要求一律不弹也不补弹;之后你点搜索框(框已对焦,系统会再要求一次)才弹出来。
    @Volatile private var edgeQuietField = -1
    @Volatile private var edgeQuietAt = 0L
    @Volatile private var edgeQuietUser = false

    private fun isEdgeListPageSearch(e: EditorInfo): Boolean {
        val h = e.hintText?.toString()?.lowercase() ?: return false
        return h.contains("下载") || h.contains("历史") || h.contains("收藏") ||
            h.contains("download") || h.contains("history") || h.contains("favorite") || h.contains("bookmark")
    }

    /** 返回 true = 这次弹出请求被拦下(onShowInputRequested 直接返回 false)。 */
    private fun edgeAutoShowBlocked(): Boolean {
        val e = currentInputEditorInfo ?: return false
        if (!isEdgePkg(e.packageName)) return false                         // 别的应用:到此为止
        if (!DictConfig.edgeFilter(applicationContext)) return false        // 开关关了:不拦
        if (e.inputType == 0) {                                             // 焦点在不能输入的容器上,弹键盘没有意义
            main.removeCallbacks(edgeShowLater)
            if (diag) AppLog.d("MyIme", "edgeFilter: 拒绝 inputType=0 的弹出请求")
            return true
        }
        if (SystemClock.elapsedRealtime() < edgeAllowUntil) return false    // 自己补弹的请求,放行
        if (isEdgeSearchField(e) && isEdgeListPageSearch(e)) {              // 下载/历史/收藏页的搜索框:页面自己对焦,不补弹
            val now = SystemClock.elapsedRealtime()
            if (edgeQuietField != e.fieldId || edgeQuietAt == 0L) {         // 这个输入会话里的第一次要求 = 页面自动对焦,拦下
                edgeQuietField = e.fieldId
                edgeQuietAt = now
                edgeQuietUser = false
            } else if (edgeQuietUser || now - edgeQuietAt >= EDGE_TAP_GAP_MS) {
                edgeQuietUser = true                                        // 之后又来要求(你点了已对焦的搜索框),放行
                main.removeCallbacks(edgeShowLater)
                if (diag) AppLog.d("MyIme", "edgeFilter: 列表页搜索框,用户再次点击,放行")
                return false
            }
            main.removeCallbacks(edgeShowLater)
            if (diag) AppLog.d("MyIme", "edgeFilter: 列表页搜索框自动对焦,不弹键盘(点一下搜索框才弹)")
            return true
        }
        if (!isEdgeSearchField(e)) return false
        main.removeCallbacks(edgeShowLater)
        main.postDelayed(edgeShowLater, EDGE_WAIT_MS)
        if (diag) AppLog.d("MyIme", "edgeFilter: Edge 搜索框要求弹键盘,先等 ${EDGE_WAIT_MS}ms")
        return true
    }

    private fun showFlagsName(flags: Int): String = when {
        flags and android.view.inputmethod.InputMethod.SHOW_FORCED != 0 -> "forced(应用强制要求)"
        flags and android.view.inputmethod.InputMethod.SHOW_EXPLICIT != 0 -> "explicit(应用主动调了 showSoftInput)"
        else -> "implicit(没人显式要求,焦点落到输入框自动弹)"
    }

    /** 键盘弹出这一刻是哪个应用、什么输入框、系统是怎么要求的。只记类型和包名,不记输入的内容;密码框连提示文字都不记。 */
    private fun editorDesc(info: EditorInfo): String {
        val now = SystemClock.elapsedRealtime()
        val type = info.inputType
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        val pwd = (cls == InputType.TYPE_CLASS_TEXT &&
            (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
            (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val clsName = when (cls) {
            InputType.TYPE_CLASS_TEXT -> "TEXT"
            InputType.TYPE_CLASS_NUMBER -> "NUMBER"
            InputType.TYPE_CLASS_PHONE -> "PHONE"
            InputType.TYPE_CLASS_DATETIME -> "DATETIME"
            0 -> if (type == 0) "NULL(不是真输入框,多半是容器抢了焦点)" else "TEXT(应用漏填类别,按文本框处理)"
            else -> "?"
        }
        val action = when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> "SEARCH"
            EditorInfo.IME_ACTION_GO -> "GO"
            EditorInfo.IME_ACTION_SEND -> "SEND"
            EditorInfo.IME_ACTION_NEXT -> "NEXT"
            EditorInfo.IME_ACTION_DONE -> "DONE"
            EditorInfo.IME_ACTION_NONE -> "NONE"
            else -> "UNSPEC"
        }
        val sb = StringBuilder()
        sb.append("pkg=").append(info.packageName)
        sb.append(" inputType=0x").append(Integer.toHexString(type)).append('(').append(clsName).append(')')
        sb.append(" imeOptions=0x").append(Integer.toHexString(info.imeOptions)).append('(').append(action).append(')')
        sb.append(" fieldId=").append(info.fieldId)
        if (!info.fieldName.isNullOrEmpty()) sb.append(" fieldName=").append(info.fieldName)
        if (!pwd) {
            val hint = info.hintText?.toString()?.replace('\n', ' ')?.take(24)
            if (!hint.isNullOrEmpty()) sb.append(" hint=").append(hint)
        }
        sb.append(" viewShown=").append(isInputViewShown)
        sb.append(" hardKb=").append(resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS)
        if (lastShowReqAt > 0) {
            sb.append(" req=").append(showFlagsName(lastShowReqFlags).substringBefore('(')).append(" +").append(now - lastShowReqAt).append("ms")
        }
        if (lastShowAt > 0) sb.append(" sinceLastShow=").append(now - lastShowAt).append("ms")
        lastShowAt = now
        return sb.toString()
    }
    // 所有写文件(带 fsync,可能几十毫秒)都放这里,不会排在候选查询前面。
    // 线程降到后台优先级:系统会把它放到小核 / 后台 cgroup,不和打字的主线程、候选查询线程抢大核(写盘主要是等 IO,慢一点用户感觉不到)
    private val ioPool = Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "myime-io")
    }

    @Volatile private var pinyinEngine: Engine? = null
    @Volatile private var strokeEngine: Engine? = null
    @Volatile private var englishEngine: EnglishEngine? = null
    private val loader = Executors.newSingleThreadExecutor()   // 词库加载单独一个线程,不堵住候选查询
    private var loadedStamp = ""
    private var lastStampCheck = 0L
    private val dictState = IntArray(3)          // 0 没加载 1 加载中 2 已试过
    private var dictGen = 0                      // 词库被换/释放一次就加一,过期的加载结果直接丢掉

    private var keyboardView: KeyboardView? = null
    private var candidateBar: CandidateBarView? = null
    private var emojiPanel: EmojiPanelView? = null
    private var symbolPanel: SymbolPanelView? = null
    private var clipPanel: ClipboardPanelView? = null
    private var settingsPanel: SettingsPanelView? = null
    private var choicePanel: SettingsPanelView? = null     // 键盘选择(拼音/笔画/英文)
    private var adjustOverlay: AdjustOverlayView? = null
    private var floatHandle: FloatHandleView? = null
    private var inputRoot: FrameLayout? = null
    private var boxView: FrameLayout? = null
    private var adjusting = false           // 正在「键盘调节」

    // 输入翻译:翻译开着时,键盘打的字都先进翻译框(transBuf);停一下就拿去翻译,译文实时写进目标输入框(当作组合区);
    // 点「完成」/ 回车 = 译文留在目标输入框里,翻译框清空。所有对输入框的操作都经过 getCurrentInputConnection(),
    // 翻译开着时它返回一个 TransIc,把「上屏 / 退格 / 回车」改成对翻译框的操作,其余代码不用改。
    private var transBar: TranslateBarView? = null
    private var transOn = false             // 设置里的开关
    private var transAllowed = false        // 当前输入框能不能用(密码 / 数字 / 邮箱框不能)
    private var transActive = false         // transOn && transAllowed:翻译框显示、打字进翻译框
    private val transBuf = StringBuilder()  // 翻译框里的原文
    private var transSrc = ""               // 目标输入框里现在这份译文对应的原文
    private var transShown = ""             // 目标输入框里现在的译文(组合区)
    private var transInflight: String? = null   // 正在翻译的原文,同一句不重复请求
    @Volatile private var transGen = 0     // 原文每变一次加一,过期的翻译结果直接丢掉(后台线程也读它,排队里的过期请求不会发出去)
    private var transStatus = TranslateBarView.STATUS_NONE
    private var transFinishing = false      // 点了完成但译文还没回来:回来后再收尾
    private var transFilled = false         // 翻译框有没有字(回车键上的「完成」跟着变)
    private var transBypass = false         // true:暂时直接操作目标输入框(翻译框空时的回车 / 光标编辑页)
    private var transPair = 0               // Translator.pairs 的序号
    private var transIc: TransIc? = null
    private var transIcReal: InputConnection? = null
    private val netPool = Executors.newSingleThreadExecutor()   // 联网翻译单独一个线程(不堵候选查询);一次只发一个请求,排队里过期的直接跳过
    private var transNetCb: ConnectivityManager.NetworkCallback? = null   // 没网时临时挂上,网络回来重试一次就摘掉
    private val transRun = Runnable { startTranslate() }

    // 剪贴板历史:最多 500 条。内存里一份,变了就落盘(ClipStore),切换输入法、进程被回收、重启手机后还在。
    private val clips = ArrayList<String>()

    // 上了锁的条目(按文字认):不能被删除,也不会被"超过 500 条挤掉最旧的"挤掉。随剪贴板文件一起落盘。
    private val locked = LinkedHashSet<String>()

    // 回收箱:剪贴板里删掉的内容先放这里,最多 10 条;最新删的在最前(界面最上面),满了挤掉最后一条(最旧的)。同样会落盘。
    private val trash = ArrayList<String>()
    private var ownClipClearAt = 0L   // 我们自己清空系统剪贴板的时刻:清空会再触发一次回调,那次不用再读
    private var sensitiveClipTs = 0L  // 只保存系统描述中的状态和时间戳,绝不保存敏感正文
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val t = ownClipClearAt
        if (t != 0L) {
            ownClipClearAt = 0L
            if (SystemClock.uptimeMillis() - t < 1500L) {
                setSensitiveClipState(false)
                return@OnPrimaryClipChangedListener
            }
        }
        captureClipboardNow()
    }

    // 总开关「清空系统剪贴板」:开(默认)= 收进历史后清空系统剪贴板,别的 app 读不到;关 = 只收进历史,系统剪贴板照常可用。
    // 存在 clipcfg 设置里(会随备份还原)。进程里只有这一份,切换时同步更新。
    private var clipWipe = true
    private var lastSysClip: String? = null   // 开关关着时:上次从系统剪贴板收进来的文字,键盘再次弹出时同样的内容不重复顶到最前

    private var textMode = Mode.PINYIN      // 最近使用的文字模式(拼音/笔画/英文)
    private var chineseMode = Mode.PINYIN   // 最近使用的中文方式(拼音/笔画)
    private var mode = Mode.PINYIN          // 当前显示的页面(也可能是符号/数字/编辑)
    private var secureField = false         // 密码框:只允许英文/符号,不使用组合区
    private var shift = false              // 字母显示/输入大写
    private var shiftLock = false           // true = 锁定大写;false 且 shift=true = 只大写下一个字母
    private var selecting = false           // 光标编辑页的「选择」状态
    private var enterLabel: String? = null  // null = 用回车图标
    private var layoutComposing = false
    private var englishAssist = false       // 当前输入框是否启用英文补全 / 联想 / 纠错
    private var allowLearn = false          // 当前输入框是否记录我的用词
    private var prevWord: String? = null    // 上一个已上屏的英文词(小写),给联想用
        set(v) {
            field = v
            englishEngine?.prev = v
        }
    // 英文:自动改正后按退格还原、标点吃掉点候选时自动补的空格、双击空格打句号
    private class AutoFix(val typed: String, val fixed: String, var tail: String)
    private var autoFix: AutoFix? = null        // 刚刚自动改正的这一次(typed 打的 → fixed 改成的,tail 是紧跟着的空格/标点)
    private var noAutoWord: String? = null      // 退格还原出来的原词:再提交时不要又改回去
    private var softSpace = false               // 点候选后自动补的空格还在光标前(下一个键是标点就吃掉它)
    private var softSpaceNow = false            // 本次按键开始时 softSpace 的值(onKey 里取走)
    private var lastSpaceAt = 0L                // 上一次按空格键的时间,双击打句号用
    private var prevChinese2: String? = null  // 再上一个词(两词上下文,更准)
    // 造词:同一次输入里连续选了几段拼音候选,记下每一段,选完时拼成新词(见 PinyinEngine.makeWord)
    private val wordCodes = ArrayList<String>()
    private val wordTexts = ArrayList<String>()
    private var wordTail: String? = null
    private var prevChinese: String? = null   // 上一个上屏的中文词,给中文联想("我常在 X 后面打 Y")和拼音候选排序用
        set(v) {
            prevChinese2 = if (v == null) null else field   // 设新词时,旧的退到"上上个";清空时两个一起清
            field = v
            (pinyinEngine as? PinyinEngine)?.let { it.prev = v; it.prev2 = prevChinese2 }
        }
    private var assocKey: String? = null      // 中文联想:接着往下查词库的前缀
    private var lastOwnEditAt = 0L            // 我们自己最近一次改输入框的时间,用来分辨光标是不是被用户挪了

    /** 联想词显示一会儿就收回去,把工具栏还给用户。 */
    private val assocClear = Runnable {
        if (composing.isEmpty() && candidatesFor.isEmpty() && candidates.isNotEmpty()) {
            queryGen++
            applyCandidates("", emptyList())
        }
    }

    private companion object {
        const val KIND_PINYIN = 0
        const val KIND_STROKE = 1
        const val KIND_ENGLISH = 2
        const val FILTER_MAX = 8          // 笔画筛选最多打几笔
        const val TRASH_MAX = 10          // 回收箱最多放几条
        const val EDGE_WAIT_MS = 120L     // Edge 搜索框要求弹键盘后先等多久(实测焦点转走用了 32~64ms)
        const val EDGE_ALLOW_MS = 800L    // 补弹键盘时放行多久
        const val EDGE_TAP_GAP_MS = 400L  // 列表页搜索框:第一次要求之后隔这么久再来的要求,算用户点的
        const val CLIP_SAVE_DELAY_MS = 2000L   // 新复制/删除之后多久写一次盘(期间的改动合并)
        const val CLIP_NOTICE_MS = 3000L   // 剪贴板提示在候选栏上停留的时间
        const val MAX_CLIP_CHARS = 50000   // 单条剪贴板最多保存的字数,更长的不收(原来 10000,一份长说明文档就超了,收不进历史、编辑页的粘贴也粘不出来)
        const val MAX_CLIP_TOTAL = 300_000   // 剪贴板历史所有条目加起来最多多少字,超了挤掉最旧的(上锁的不挤)
        const val MAX_COPY_WORDS = 300     // 一次复制最多把多少个不同的英文词记成「选过的词」(防止整篇文章把真正选过的挤掉)
        const val TRANS_DEBOUNCE_MS = 600L   // 翻译框停多久才去翻:越长请求越少越省电,越短译文越跟手
        const val NEAR_IDLE_MS = 350L        // 拼音输入停多久才试「相邻键整句改正」:不是每次按键都算
        const val QUICK_RETYPE_MS = 1500L    // 退格删掉一个字母后,多久之内在同一位打了它的相邻键,算「按错了又改」
        const val PICK_BUCKETS = 6           // 选词位置统计分几格:第 1~5 个,和第 6 个以后
    }

    private val composing = StringBuilder()

    // 手指落点提示(35):leanLetters 是按键盘打下来的字母(和 composing 对得上才有效),leanBuf 是每个字母上手指偏向的相邻键(没偏向是空格)
    private val leanLetters = StringBuilder()
    private val leanBuf = StringBuilder()

    /** 刚往 composing 末尾追加了一个字母(追加前长度是 before):记下键盘报的落点偏向。对不上之前记的字母,就当前面都没有偏向。 */
    private fun noteLean(before: Int) {
        val lean = keyboardView?.lastLean ?: ' '
        var ok = leanLetters.length >= before && composing.length > before
        if (ok) {
            for (i in 0 until before) {
                if (leanLetters[i] != composing[i]) {
                    ok = false
                    break
                }
            }
        }
        if (!ok) leanBuf.setLength(0)
        if (leanBuf.length > before) leanBuf.setLength(before)
        while (leanBuf.length < before) leanBuf.append(' ')
        leanBuf.append(lean)
        leanLetters.setLength(0)
        leanLetters.append(composing)
        checkQuickRetype(before)
    }

    /** 查询用的落点提示:只有 composing 正好是按键盘一个个打出来的前缀时才有;否则 null。 */
    private fun leanHintFor(code: String): LeanHint? {
        val n = code.length
        if (n == 0 || leanLetters.length < n || leanBuf.length < n) return null
        for (i in 0 until n) {
            if (leanLetters[i].lowercaseChar() != code[i].lowercaseChar()) return null
        }
        return LeanHint(code.lowercase(), leanBuf.substring(0, n))
    }

    // 相邻键整句改正(37):输入停下来以后试一次,有把握的只在预览行左边给「是不是 xxx」,不动候选
    private var nearRun: Runnable? = null
    private var lastNearKey: String = ""   // 最近一次安排「停下来后改正」时的输入串(对不上就不用)
    private var nearKeyWanted = true

    // 按错的反馈(40、41):用户把某个字母改成了它的相邻键,告诉键盘的触点偏移(KeyboardView.noteTouchError)
    private var bsLetter = '\u0000'   // 刚用退格删掉的字母(没删过是 0)
    private var bsPos = -1             // 它原来在输入串的第几位
    private var bsAt = 0L

    /** 退格删掉了输入串里第 pos 位的字母 c:记下来,马上在同一位打了它的相邻键就是「按错了又改」。 */
    private fun noteDeleted(c: Char, pos: Int) {
        bsLetter = if (c in 'a'..'z' || c in 'A'..'Z') c.lowercaseChar() else '\u0000'
        bsPos = pos
        bsAt = SystemClock.uptimeMillis()
    }

    /**
     * 刚在第 before 位打了新字母:如果上一步是退格删掉同一位的字母、间隔不到 QUICK_RETYPE_MS、而且新字母是被删字母的相邻键,
     * 就当作「按错了又改」告诉触点偏移。只用一次;其余情况不记。
     */
    private fun checkQuickRetype(before: Int) {
        val gone = bsLetter
        if (gone == '\u0000') return
        bsLetter = '\u0000'
        if (before != bsPos || SystemClock.uptimeMillis() - bsAt > QUICK_RETYPE_MS || before >= composing.length) return
        val y = composing[before].lowercaseChar()
        if (y == gone || Typo.neighbors(gone).indexOf(y) < 0) return
        keyboardView?.noteTouchError(gone, y)
    }

    // 候选统计(46):只在调试日志开着时统计,只在内存里,不存任何文字内容
    private val pickRank = IntArray(PICK_BUCKETS)   // 选的是第几个候选(0 起,最后一格是更靠后的)
    private var pickTotal = 0
    private val topSeen = HashMap<String, String>()   // 输入串 → 上一次的第一候选(最多记 256 个,满了清空)
    private var topChecks = 0                         // 同一个输入串又出现了几次
    private var topChanges = 0                        // 其中第一候选换了人几次(上一个词变了、学到新词也算)

    private fun notePick(index: Int) {
        pickRank[if (index >= PICK_BUCKETS) PICK_BUCKETS - 1 else index]++
        pickTotal++
        if (pickTotal % 20 == 0) AppLog.d("MyIme", pickStatsLine())
    }

    private fun noteTop(code: String, first: String) {
        if (topSeen.size > 256) topSeen.clear()
        val old = topSeen.put(code, first) ?: return
        topChecks++
        if (old != first) topChanges++
    }

    private fun pickStatsLine(): String {
        val sb = StringBuilder("选词位置(共${pickTotal}次):")
        for (i in 0 until PICK_BUCKETS) {
            if (i > 0) sb.append(' ')
            sb.append(if (i == PICK_BUCKETS - 1) "第${i + 1}个以后" else "第${i + 1}个").append('=').append(pickRank[i])
            if (pickTotal > 0) sb.append('(').append(pickRank[i] * 100 / pickTotal).append("%)")
        }
        sb.append(";同一输入串第一名换人 ").append(topChanges).append('/').append(topChecks)
        return sb.toString()
    }

    // 组合文本(拼音):已经选好的词先攒在这里,不进目标输入框,只在预览条里和剩下的拼音一起显示;
    // 拼音全选完 / 按空格 / 打标点 / 回车 / 切换时一次性上屏。pickStack 记每次选词(词, 它对应的拼音),退格时按它还原。
    private val pending = StringBuilder()
    private val pickStack = ArrayList<Array<String>>()

    // 拼音里的笔画筛选(音形混输):filterOn = 「笔筛」开着,这时 h s p n z 五个键当笔画用;filterStrokes = 已经打的笔画(hspnz)。
    // 一段拼音选完、清空、换页都会复位;只在用户按了「笔筛」时才有,平时这两个量不动、查询也完全走原来的路。
    @Volatile private var filterOn = false   // 词库加载线程也会看一眼,决定要不要顺便建反查索引
    private val filterStrokes = StringBuilder()

    // 笔画页的「整字」:开着时只要笔画数刚好等于输入的字(不是前缀匹配)。同样随这一段输入复位。
    private var exactOn = false
    private var candidates: List<Candidate> = emptyList()
    @Volatile private var readingOn = false   // 「显示读音」开关的缓存值:每次出候选都读设置太浪费,只在弹出键盘和点开关时更新
    private var candidatesFor = ""
    @Volatile private var queryGen = 0   // 后台线程也要读:排队的旧查询靠它判断自己是否已过期

    // ------------------------------------------------------------ 生命周期

    override fun onCreate() {
        super.onCreate()
        KbSize.load(this)
        try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).addPrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
            // 注册失败只是没有剪贴板历史,不影响输入
        }
        loadedStamp = DictStore.stamp(applicationContext)
        clipWipe = getSharedPreferences("clipcfg", MODE_PRIVATE).getBoolean("wipe", true)
        loadClips()
        ClipSync.attach(applicationContext, clipSyncHost)   // 剪贴板多设备联动(默认关着;开了才会联网)
        AppLog.init(applicationContext)
        refreshDiag()
        if (diag) AppLog.d("MyIme", "service created (进程新启动或服务重建;之后若还要重新加载词库就是冷启动)")
    }

    // ------------------------------------------------------------ 剪贴板历史(内存 + 落盘)

    /** 服务创建时读一次(文件很小);之后只在内容变了时写,没有定时任务。 */
    private fun loadClips() {
        try {
            val d = ClipStore.load(applicationContext, 500, TRASH_MAX)
            clips.clear(); clips.addAll(d.clips)
            locked.clear(); locked.addAll(d.locked.filter { it in d.clips })
            trash.clear(); trash.addAll(d.trash)
        } catch (e: Exception) {
            // 读不出来就当空的
        }
    }

    private var clipsDirty = false
    private var trashDirty = false
    private var clipSavePending = false
    private val clipFlush = Runnable { flushClips() }

    /**
     * 内容变了,只记下哪个文件脏了(写文件要刷盘,又耗电又磨闪存,不能每改一下写一次)。
     * urgent(新复制的内容、删除):内容已经从系统剪贴板清掉,只在内存里,所以 2 秒后写一次,这 2 秒里的多次改动合并成一次;
     * 不紧急的(只是点用后挪到最前、调了顺序):不设定时,等键盘收起时和别的数据一起写。都不是轮询,没有变化就没有任何动作。
     */
    private fun markClips(clipsChanged: Boolean, trashChanged: Boolean, urgent: Boolean) {
        if (clipsChanged) clipsDirty = true
        if (trashChanged) trashDirty = true
        if (urgent && !clipSavePending) {
            clipSavePending = true
            main.postDelayed(clipFlush, CLIP_SAVE_DELAY_MS)
        }
        if (!clipSyncApplying) ClipSync.onLocalChange(applicationContext, urgent)   // 联动开着:几秒后同步(别的设备传来的改动不算,免得白传一轮)
    }

    private var clipSyncApplying = false

    /** 剪贴板多设备联动用:读出 / 换掉三份列表(都在主线程)。换掉之后照常落盘、刷新剪贴板页。 */
    private val clipSyncHost = object : ClipSync.Host {
        override val maxItems: Int get() = 500
        override val maxChars: Int get() = MAX_CLIP_TOTAL
        override val maxTrash: Int get() = TRASH_MAX

        override fun lists(): ClipSyncCore.Lists = ClipSyncCore.Lists(ArrayList(clips), LinkedHashSet(locked), ArrayList(trash))

        override fun apply(l: ClipSyncCore.Lists) {
            clipSyncApplying = true
            try {
                clips.clear(); clips.addAll(l.clips)
                locked.clear(); locked.addAll(l.locked)
                trash.clear(); trash.addAll(l.trash)
                markClips(clipsChanged = true, trashChanged = true, urgent = true)
            } finally {
                clipSyncApplying = false
            }
            if (mode == Mode.CLIPBOARD) {
                clipPanel?.setLocked(locked.toSet())
                clipPanel?.setItems(clips.toList())
                clipPanel?.setTrash(trash.toList())
            }
        }

        override fun onStatus() {
            if (mode == Mode.CLIPBOARD) clipPanel?.setSyncStatus(ClipSync.statusLine(applicationContext))
        }
    }

    /** 把脏的文件写出去(只写变了的那个)。主线程拿快照,后台线程写;sync = 服务销毁时直接写。 */
    private fun flushClips(sync: Boolean = false) {
        main.removeCallbacks(clipFlush)
        clipSavePending = false
        if (!clipsDirty && !trashDirty) return
        val c = if (clipsDirty) clips.toList() else null
        val k = if (clipsDirty) locked.toList() else emptyList()
        val t = if (trashDirty) trash.toList() else null
        clipsDirty = false
        trashDirty = false
        val ctx = applicationContext
        if (!sync) {
            try {
                ioPool.execute { ClipStore.save(ctx, c, t, k) }
                return
            } catch (e: Exception) {
                // 写线程已关(服务正在销毁):直接写
            }
        }
        ClipStore.save(ctx, c, t, k)
    }

    /** 剪贴板里删掉的内容放进回收箱。texts 要按它们在剪贴板里的顺序给(上面新、下面旧),原样放到回收箱最前面。 */
    private fun moveToTrash(texts: List<String>) {
        if (texts.isEmpty()) return
        val batch = if (texts.size > TRASH_MAX) texts.subList(0, TRASH_MAX) else texts   // 一次删得比 10 条多:留靠前的(新的),挤掉后面最旧的
        trash.removeAll(batch.toSet())   // 回收箱里已经有同样的内容:挪到最前,不重复
        trash.addAll(0, batch)
        while (trash.size > TRASH_MAX) trash.removeAt(trash.size - 1)
    }

    // ------------------------------------------------------------ 词库:按需加载
    // 词库加载后一直留在内存里,键盘收起、闲置、系统内存紧张时都不主动释放:放在内存里不耗电,
    // 重新加载(读缓存、建索引)才耗 CPU。只有词库文件被换掉时才释放(见 releaseDicts)。

    /** 当前页面要用哪个词库,就加载哪个(只加载一次)。没用到的词库不读,不占内存。 */
    private fun warmUp() {
        when (mode) {
            Mode.PINYIN -> loadKind(KIND_PINYIN)
            Mode.STROKE -> loadKind(KIND_STROKE)
            Mode.ENGLISH -> if (englishAssist) loadKind(KIND_ENGLISH)
            else -> {}
        }
    }

    private fun loadKind(kind: Int) {
        if (dictState[kind] != 0) return
        dictState[kind] = 1
        val gen = dictGen
        loader.execute {
            if (gen != dictGen) return@execute   // 排队期间词库已被换/释放:不用再读了
            val ctx = applicationContext
            EmojiWords.ensure(ctx)               // 候选旁边的表情对照表(很小),先于词库读好
            val t0 = android.os.SystemClock.elapsedRealtime()
            val engine: Any? = when (kind) {
                KIND_PINYIN -> DictLoader.loadPinyin(ctx)
                KIND_STROKE -> DictLoader.loadStroke(ctx)
                else -> DictLoader.loadEnglish(ctx)
            }
            // 只在 adb logcat 里看得到(标签 MyIme),且只在调试日志打开时:每次加载词库花了多少毫秒
            if (diag) AppLog.d("MyIme", "load dict kind=$kind ${android.os.SystemClock.elapsedRealtime() - t0}ms ok=${engine != null}")
            main.post {
                if (gen == dictGen) {
                    when (kind) {
                        KIND_PINYIN -> {
                            pinyinEngine = engine as Engine?
                            (engine as? PinyinEngine)?.let {
                                it.chain = UserData.chain(applicationContext)
                                it.words = UserData.words(applicationContext)
                                it.prev = prevChinese
                                it.prev2 = prevChinese2
                            }
                        }
                        KIND_STROKE -> {
                            strokeEngine = engine as Engine?
                            applyStrokeConfig()
                        }
                        else -> {
                            val en = engine as EnglishEngine?
                            en?.prev = prevWord
                            en?.pick = UserData.englishPick(applicationContext)
                            englishEngine = en
                        }
                    }
                    dictState[kind] = 2 // 不管成败都算试过一次,不会反复重试
                    if (composing.isNotEmpty()) requery()
                    else if (kind == KIND_PINYIN && assocKey != null) showChineseAssoc()
                }
            }
            // 用户正开着「笔筛」才读的笔画词库:顺便把反查索引建好(平时用笔画页不建,不多耗一点电)
            if (kind == KIND_STROKE && gen == dictGen && filterOn) (engine as? StrokeEngine)?.prepareFilter()
            // 词库交给主线程之后,接着在这个后台线程把联想用的排序下标建好:
            // 否则第一次出联想词时要现场给整个词库排序,联想词就会慢半拍才出来
            if (kind == KIND_PINYIN && gen == dictGen) {
                (engine as? PinyinEngine)?.let {
                    it.prepareFollowers()
                    it.warmUp()
                    // 开着模糊音就顺便把折叠后的索引建好(不开就什么都不做)
                    it.fuzzyMask = DictConfig.fuzzy(ctx)
                    it.prepareFuzzy()
                }
            }
        }
    }

    /** 放掉所有词库:词库文件被下载 / 手动换过。下次用到时 warmUp 会重新加载。 */
    private fun releaseDicts() {
        dictGen++
        EmojiWords.release()
        pinyinEngine = null
        strokeEngine = null
        englishEngine = null
        for (i in dictState.indices) dictState[i] = 0
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        main.removeCallbacks(edgeShowLater)   // 键盘收起了,还没补弹的就作废
        if (diag && lastShowAt > 0) AppLog.d("MyIme", "hidden after ${SystemClock.elapsedRealtime() - lastShowAt}ms")
        // 键盘收起了:没发出的翻译、没回来的请求、挂着的网络回调都放掉,不在后台耗电耗流量
        transBar?.dismissPopup()
        candidateBar?.dismissPinPopup()
        main.removeCallbacks(transRun)
        transGen++
        transInflight = null
        transFinishing = false
        unwatchNetwork()
        main.removeCallbacks(assocClear)
        capsPending = false
        main.removeCallbacks(capsFallback)
        flushClips()   // 剪贴板有没写的改动,和下面的学习数据一起落盘
        ioPool.execute {
            UserData.saveAll()                          // 学习数据只在键盘隐藏时落盘,打字过程中不写文件
            BackupManager.maybeAuto(applicationContext) // 开着自动备份、数据有变化、距上次够久时,另开线程备份一次
            LearnSync.maybe(applicationContext, true)   // 多机同步:新学的攒够了、距上次上传够久,先拉取合并再上传(另开线程;不满足条件几步判断就返回)
            ClipSync.onHidden(applicationContext)       // 剪贴板联动:本机有还没传出去的改动就传(默认关着;不满足条件几步判断就返回)
        }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        ioPool.execute {
            LearnSync.maybe(applicationContext, false)   // 多机同步:距上次拉取够久就拉一次别的手机的更新(没变化只列一次目录)
            ClipSync.onShown(applicationContext)         // 剪贴板联动:距上次够久(15 秒)就拉一次别的设备的新内容(默认关着)
        }
        // 收起前翻译框里还有没翻完的字:现在补翻一次
        if (transActive && transBuf.isNotBlank() && transBuf.toString() != transSrc) {
            transStatus = TranslateBarView.STATUS_NONE
            startTranslate()
        }
    }

    /** 系统要回收内存了(进程可能随后被杀):还没写出去的学习数据和剪贴板先落盘,不靠 onDestroy(被杀时不会走到)。 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        try {
            flushClips()
            ioPool.execute { UserData.saveAll() }
        } catch (e: Exception) {
            // 服务正在销毁:onDestroy 里会同步写
        }
    }

    override fun onDestroy() {
        try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).removePrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
        }
        main.removeCallbacks(assocClear)
        main.removeCallbacks(capsFallback)
        main.removeCallbacks(transRun)
        main.removeCallbacks(edgeShowLater)
        unwatchNetwork()
        netPool.shutdownNow()
        UserData.saveAll()
        ClipSync.detach(clipSyncHost)
        flushClips(sync = true)   // 还没写的剪贴板改动同步写掉,服务马上要销毁了
        worker.shutdownNow()
        ioPool.shutdown()   // 不打断正在写的文件,让排队的保存写完
        loader.shutdownNow()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    /**
     * 输入翻译开着时,返回一个「假」的输入连接:上屏 / 退格 / 回车都落到翻译框里,而不是目标输入框。
     * 本类里所有的 currentInputConnection、sendDownUpKeyEvents 都会走到这里,所以拼音 / 笔画 / 英文 / 表情 / 符号 / 剪贴板
     * 不用各自处理。要直接操作目标输入框时用 realIc(),或临时把 transBypass 置 true。
     */
    override fun getCurrentInputConnection(): InputConnection? {
        val real = super.getCurrentInputConnection() ?: return null
        if (!transActive || transBypass) return real
        val w = transIc
        if (w != null && transIcReal === real) return w
        val n = TransIc(real)
        transIc = n
        transIcReal = real
        return n
    }

    private fun realIc(): InputConnection? = super.getCurrentInputConnection()

    override fun onCreateInputView(): View {
        val bar = CandidateBarView(
            this,
            { index -> onCandidatePicked(index) },
            { tool -> onTool(tool) },
            { closeCandidates() },
            { index -> onChunkTap(index) },
            { applyHintFix() },
        )
        val kb = KeyboardView(this, this)
        val bubble = BubbleView(this)   // 长按气泡单独画在键盘上方这一层(见 BubbleView),不让气泡动画每帧都重画整个键盘
        kb.bubbleHost = bubble
        val emoji = EmojiPanelView(this, object : EmojiPanelView.Listener {
            override fun onEmoji(emoji: String) {
                currentInputConnection?.commitText(emoji, 1)
            }

            override fun onBack() {
                leavePage()
            }

            override fun onBackspace() {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            }
        })
        val symbol = SymbolPanelView(this, object : SymbolPanelView.Listener {
            override fun onSymbol(text: String) {
                val ic = currentInputConnection ?: return
                commitTo(ic, text)
                prevWord = null      // 打了符号:英文联想 / 中文联想都断开
                breakAssoc()
                leavePage()          // 点一个符号就输入并回到键盘
            }

            override fun onBack() {
                leavePage()
            }

            override fun onBackspace() {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            }
        })
        val clip = ClipboardPanelView(this, object : ClipboardPanelView.Listener {
            override fun onPasteSensitive() {
                val current = try {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                } catch (e: Exception) {
                    null
                }
                val desc = current?.description
                val sensitive = desc?.hasMimeType("text/*") == true &&
                    desc.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
                updateSensitiveClip(sensitive, desc?.timestamp ?: 0L)
                if (!sensitive || current == null || current.itemCount == 0) {
                    clipNotice("剪贴板内容已变化")
                    return
                }
                val text = try {
                    current.getItemAt(0).coerceToText(this@MyImeService)?.toString()
                } catch (e: Exception) {
                    null
                }
                if (text.isNullOrEmpty()) {
                    clipNotice("剪贴板内容已变化")
                    return
                }
                if (!pasteFromHistory(text)) return
                wipeSystemClip()
                leavePage()
            }

            override fun onPaste(text: String) {
                if (!pasteFromHistory(text)) return   // 粘贴失败:留在剪贴板页,已弹提示
                // 点过的这一条挪到剪贴板最前面(已经在最前面就什么都不动)
                if (clips.firstOrNull() != text && clips.remove(text)) {
                    clips.add(0, text)
                    markClips(clipsChanged = true, trashChanged = false, urgent = false)   // 只是调了顺序,键盘收起时再写
                }
                leavePage()
            }

            override fun onDeleteMany(texts: List<String>) {
                val gone = texts.toSet() - locked   // 上了锁的不删(界面上本来也选不中,这里再挡一道)
                // 按剪贴板里的顺序放进回收箱(不按点选的先后),这样回收箱最下面那条永远是最旧的
                moveToTrash(clips.filter { it in gone })
                clips.removeAll(gone)
                markClips(clipsChanged = true, trashChanged = true, urgent = true)
                clipPanel?.setItems(clips.toList())
                clipPanel?.setTrash(trash.toList())
            }

            override fun onToggleLock(text: String) {
                if (text !in clips) return
                if (!locked.remove(text)) locked.add(text)
                markClips(clipsChanged = true, trashChanged = false, urgent = true)
                clipPanel?.setLocked(locked.toSet())
            }

            override fun onPasteTrash(text: String) {
                if (!pasteFromHistory(text)) return
                leavePage()
            }

            override fun onTrashDelete(texts: List<String>) {
                trash.removeAll(texts.toSet())
                markClips(clipsChanged = false, trashChanged = true, urgent = true)
                clipPanel?.setTrash(trash.toList())
            }

            override fun onToggleWipe(on: Boolean) {
                clipWipe = on
                lastSysClip = null
                getSharedPreferences("clipcfg", MODE_PRIVATE).edit().putBoolean("wipe", on).apply()
            }

            override fun onBack() {
                leavePage()
            }
        })
        val settings = SettingsPanelView(this, SettingsPanelView.settingsItems(), "功能", object : SettingsPanelView.Listener {
            override fun onAction(id: Int) {
                onSettingsAction(id)
            }

            override fun onBack() {
                leavePage()
            }
        })
        val choice = SettingsPanelView(this, SettingsPanelView.keyboardItems(), "键盘选择", object : SettingsPanelView.Listener {
            override fun onAction(id: Int) {
                onChoiceAction(id)
            }

            override fun onExtra(id: Int) {
                cycleDefaultMode()
            }

            override fun onBack() {
                leavePage()
            }
        })
        val tbar = TranslateBarView(this, object : TranslateBarView.Listener {
            override fun onPickLang(index: Int) {
                transSetLang(index)
            }

            override fun onClear() {
                transClear()
            }

            override fun onDone() {
                val ic = currentInputConnection
                if (composing.isNotEmpty() && ic != null) {
                    // 还有没选字的拼音/英文:先按最佳候选放进翻译框
                    ic.beginBatchEdit()
                    flushComposition(ic)
                    ic.endBatchEdit()
                }
                transFinish()
            }

            override fun onClose() {
                setTransOn(false)
            }
        })
        tbar.visibility = View.GONE
        transBar = tbar
        val overlay = AdjustOverlayView(this, object : AdjustOverlayView.Listener {
            override fun onAdjust() {
                applySizeLive()
            }

            override fun onReset() {
                KbSize.reset()
                applySizeLive()
            }

            override fun onConfirm() {
                exitAdjust(save = true)
            }
        })
        emoji.visibility = View.GONE
        symbol.visibility = View.GONE
        clip.visibility = View.GONE
        settings.visibility = View.GONE
        choice.visibility = View.GONE
        overlay.visibility = View.GONE
        bar.infoHandler = { index -> requestInfo(index) }
        candidateBar = bar
        keyboardView = kb
        emojiPanel = emoji
        symbolPanel = symbol
        clip.setWipe(clipWipe)
        clip.setSensitive(sensitiveClipTs)
        clipPanel = clip
        settingsPanel = settings
        choicePanel = choice
        choice.extraLabel = defaultModeLabel()
        adjustOverlay = overlay

        val handle = FloatHandleView(this, object : FloatHandleView.Listener {
            override fun onMove() {
                applyBoxSize()
            }

            override fun onResize() {
                applyBoxSize()   // 只是缩放,不用重新排版
            }

            override fun onDone() {
                KbSize.save(this@MyImeService)
                inputRoot?.requestLayout()   // 让系统按新位置重算「哪里接收触摸」
            }

            override fun boxHeightPx(): Int = boxView?.height ?: 0
        })
        floatHandle = handle
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false   // 顶排长按的小气泡要能画到键盘视图上方,盖住候选栏
            addView(
                handle,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                tbar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                bar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            for (v in listOf<View>(kb, emoji, symbol, clip, settings, choice)) {
                addView(
                    v,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        }
        // box 是整个键盘(候选栏 + 键盘/面板 + 调节遮罩),宽度、左边距、离底距离由「键盘调节」决定
        val box = FrameLayout(this).apply {
            clipChildren = false
            addView(
                col,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                bubble,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        boxView = box
        val root = FrameLayout(this).apply {
            clipChildren = false
            addView(
                box,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.START or Gravity.BOTTOM,
                ),
            )
        }
        inputRoot = root
        box.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ -> v.pivotY = (bottom - top).toFloat() }
        applyBoxSize()
        refreshLayout(animate = false)
        return root
    }

    // ------------------------------------------------------------ 键盘调节

    /**
     * 把 KbSize 应用到 box 上。
     *  - 贴底模式:宽度、左边距、离底距离走布局参数。
     *  - 悬浮模式:键盘按固定宽度排好版,再用缩放 + 平移摆到指定位置(不重新排版,所以拖动、缩放都能跟手)。
     */
    private fun applyBoxSize() {
        val box = boxView ?: return
        val root = inputRoot
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val lp = box.layoutParams as FrameLayout.LayoutParams
        if (KbSize.floating) {
            val refW = KbSize.floatRefWidthPx(this)
            val s = KbSize.scale.coerceIn(KbSize.MIN_SCALE, KbSize.maxScale(this))
            val visW = refW * s
            val visH = box.height * s
            val left = (sw * KbSize.leftFrac).coerceIn(0f, (sw - visW).coerceAtLeast(0f))
            var bottom = dpf(KbSize.bottomDp)
            if (box.height > 0) bottom = bottom.coerceIn(0f, (dm.heightPixels - visH - dpf(24f)).coerceAtLeast(0f))
            if (lp.width != refW || lp.leftMargin != 0 || lp.bottomMargin != 0) {
                lp.width = refW
                lp.leftMargin = 0
                lp.bottomMargin = 0
                lp.gravity = Gravity.START or Gravity.BOTTOM
                box.layoutParams = lp
            }
            // 窗口撑到整屏高,键盘在里面平移;窗口其余部分在 onComputeInsets 里设成不接收触摸
            if (root != null && root.minimumHeight != dm.heightPixels) root.minimumHeight = dm.heightPixels
            box.pivotX = 0f
            box.pivotY = box.height.toFloat()
            box.scaleX = s
            box.scaleY = s
            box.translationX = left
            box.translationY = -bottom
        } else {
            box.scaleX = 1f
            box.scaleY = 1f
            box.translationX = 0f
            box.translationY = 0f
            // 调节键盘大小的过程中,窗口固定成整屏高,键盘在里面变大变小;
            // 否则每一帧都要让系统重新给窗口定尺寸,画面就会一跳一跳的
            val wantMin = if (adjusting) dm.heightPixels else 0
            if (root != null && root.minimumHeight != wantMin) root.minimumHeight = wantMin
            val w = (sw * KbSize.widthFrac).toInt().coerceAtLeast(1)
            val l = (sw * KbSize.leftFrac).toInt()
            val b = dpi(KbSize.bottomDp)
            if (lp.width != w || lp.leftMargin != l || lp.bottomMargin != b) {
                lp.width = w
                lp.leftMargin = l
                lp.bottomMargin = b
                lp.gravity = Gravity.START or Gravity.BOTTOM
                box.layoutParams = lp
            }
        }
        floatHandle?.visibility = if (KbSize.floating) View.VISIBLE else View.GONE
    }

    /**
     * 悬浮键盘:只有键盘那一块接收触摸,其余地方的点击直接落到下面的应用上;
     * 也不把应用界面往上顶(键盘盖在应用上面,想放哪放哪)。贴底的普通模式照旧。
     */
    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val box = boxView ?: return
        val root = inputRoot ?: return
        if (box.width == 0 || box.height == 0 || root.height == 0) return
        if (!KbSize.floating && !adjusting) return
        val decorH = window?.window?.decorView?.height ?: return
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val s = if (KbSize.floating) box.scaleX else 1f
        val w = (box.width * s).toInt()
        val h = (box.height * s).toInt()
        val lp = box.layoutParams as FrameLayout.LayoutParams
        val left = loc[0] + lp.leftMargin + box.translationX.toInt()
        val bottom = loc[1] + root.height - lp.bottomMargin + box.translationY.toInt()
        outInsets.contentTopInsets = decorH
        outInsets.visibleTopInsets = decorH
        outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(left, bottom - h, left + w, bottom)
    }

    private fun toggleFloating() {
        if (KbSize.floating) KbSize.exitFloating(this) else KbSize.enterFloating(this)
        KbSize.save(this)
        leavePage()   // 点完悬浮自动回到键盘(功能页里该键的颜色在 refreshLayout 里同步,下次打开就是对的)
        applySizeLive()
        floatHandle?.refresh()
        inputRoot?.requestLayout()
    }

    /** 拖动过程中实时生效:位置/宽度走布局参数,高度要让键盘和各面板重新取一次。 */
    private fun applySizeLive() {
        applyBoxSize()
        keyboardView?.refresh()
        candidateBar?.refresh()   // 版式(手机/平板)变了才会真的重算,拖动时指纹没变就直接返回
        transBar?.refresh()
        for (p in listOf<PanelView?>(emojiPanel, symbolPanel, clipPanel, settingsPanel, choicePanel)) {
            if (p != null && p.visibility == View.VISIBLE) p.refresh()
        }
    }

    private fun enterAdjust() {
        leavePage()                // 回到打字键盘,在它上面调
        adjusting = true
        adjustOverlay?.visibility = View.VISIBLE
        applyBoxSize()
        inputRoot?.requestLayout()
    }

    /** save=false:放弃这次拖动,恢复到上次保存的尺寸。 */
    private fun exitAdjust(save: Boolean) {
        if (!adjusting) return
        adjusting = false
        adjustOverlay?.visibility = View.GONE
        if (save) {
            KbSize.save(this)
        } else {
            KbSize.load(this)
        }
        applySizeLive()   // 窗口恢复成按键盘实际高度,应用界面这时才跟着调整一次
        inputRoot?.requestLayout()
    }

    // ------------------------------------------------------------ 功能页

    /** 切到指定的文字模式(拼音 / 笔画 / 英文),并回到键盘页。密码框只允许英文。 */
    private fun setTextMode(m: Mode) {
        if (secureField && m != Mode.ENGLISH) {
            leavePage()
            return
        }
        flushRawNow()
        selecting = false
        textMode = m
        if (m != Mode.ENGLISH) chineseMode = m
        mode = m
        shift = false
        shiftLock = false
        refreshLayout(animate = true)
    }

    private fun defaultModeLabel(): String = when (DictConfig.defaultMode(this)) {
        "pinyin" -> "默认:拼音"
        "stroke" -> "默认:笔画"
        "english" -> "默认:英文"
        else -> "默认:上次"
    }

    /** 点一下换一种:拼音 → 笔画 → 英文 → 上次用的。下次打开输入法时生效。 */
    private fun cycleDefaultMode() {
        val next = when (DictConfig.defaultMode(this)) {
            "pinyin" -> "stroke"
            "stroke" -> "english"
            "english" -> "last"
            else -> "pinyin"
        }
        DictConfig.setDefaultMode(applicationContext, next)
        choicePanel?.extraLabel = defaultModeLabel()
    }

    private fun onChoiceAction(id: Int) {
        when (id) {
            SettingsPanelView.ID_PINYIN -> setTextMode(Mode.PINYIN)
            SettingsPanelView.ID_STROKE -> setTextMode(Mode.STROKE)
            SettingsPanelView.ID_ENGLISH -> setTextMode(Mode.ENGLISH)
            SettingsPanelView.ID_PICKER -> {
                leavePage()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
            }
        }
    }

    private fun onSettingsAction(id: Int) {
        when (id) {
            SettingsPanelView.ID_LANG -> {
                leavePage()
                toggleLang()
            }
            SettingsPanelView.ID_METHOD -> {
                leavePage()
                if (!secureField) {
                    if (mode == Mode.ENGLISH) {
                        // 英文下点「拼音笔画」:回到中文,并换成另一种中文方式
                        chineseMode = if (chineseMode == Mode.STROKE) Mode.PINYIN else Mode.STROKE
                        toggleLang()
                    } else {
                        switchMethod()
                    }
                }
            }
            SettingsPanelView.ID_NUMBER -> gotoPage(Mode.NUMBER)
            SettingsPanelView.ID_SYMBOL -> gotoPage(Mode.SYMBOL)
            SettingsPanelView.ID_EMOJI -> gotoPage(Mode.EMOJI)
            SettingsPanelView.ID_CLIP -> gotoPage(Mode.CLIPBOARD)
            SettingsPanelView.ID_EDIT -> gotoPage(Mode.EDIT)
            SettingsPanelView.ID_IME -> {
                leavePage()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
            }
            SettingsPanelView.ID_FLOAT -> toggleFloating()
            SettingsPanelView.ID_TRAD -> {
                // 简 ↔ 繁:切换后自动回到键盘;繁体开着时拼音、笔画的候选都显示繁体,简体时都显示简体
                DictConfig.setStrokeTradFirst(applicationContext, !DictConfig.strokeTradFirst(applicationContext))
                applyStrokeConfig()
                refreshTradKey()
                leavePage()   // 点完自动回到键盘
                if ((mode == Mode.STROKE || mode == Mode.PINYIN) && composing.isNotEmpty()) requery()   // 正在打字的话候选马上换成新字形
            }
            SettingsPanelView.ID_READING -> {
                // 候选上方的读音 开 ↔ 关:存下来、整格变色、自动回到键盘;正在打字的话候选马上带上 / 去掉读音
                readingOn = !readingOn
                DictConfig.setShowReading(applicationContext, readingOn)
                if (!readingOn) ToneMap.release()   // 关了就把声调表放掉
                chunkReadCache.clear()
                refreshTradKey()
                leavePage()
                pushToBar(candidates)
                refreshLayout(animate = false)   // 词块行的读音一行跟着开 / 关
            }
            SettingsPanelView.ID_TRANS_MS -> {
                onTransKey(Translator.MS)
                leavePage()   // 点完翻译自动回到键盘
            }
            SettingsPanelView.ID_TRANS_GOOGLE -> {
                onTransKey(Translator.GOOGLE)
                leavePage()
            }
            SettingsPanelView.ID_ADJUST -> {
                // 键盘调节是给贴底模式用的,悬浮模式用顶上的拖动条
                if (KbSize.floating) {
                    KbSize.exitFloating(this)
                    KbSize.save(this)
                    applySizeLive()
                }
                enterAdjust()
            }
            SettingsPanelView.ID_APP -> {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            SettingsPanelView.ID_DICT -> {
                startActivity(Intent(this, DictManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            SettingsPanelView.ID_HIDE -> requestHideSelf(0)
        }
    }

    /**
     * 输入框的类别,按「默认当文本框」认:只有数字 / 电话 / 日期是明确的别的类别,
     * 其余(包括应用漏填类别、只带了「多行」之类标记的,如抖音直播间评论框 0x20000)都当文本框,英文候选和翻译框才会开。
     * 只有 inputType 整个是 0(游戏、终端、容器抢焦点,什么信息都没给)才算「不是输入框」,保持原样不开英文补全。
     * 密码、邮箱等要关的,仍由下面按变体位单独判断。
     */
    private fun effectiveInputClass(type: Int): Int {
        if (type == 0) return 0
        return when (val cls = type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> cls
            else -> InputType.TYPE_CLASS_TEXT
        }
    }

    /** 提示文字 / 字段名里带「密码」「password」等:应用把密码框报成普通文本时,靠这个认出来(弹出时判断一次,不耗电)。 */
    private val secretHint = Regex("密码|password|passwd|passcode|\\bpwd\\b|\\bpin\\b", RegexOption.IGNORE_CASE)

    private fun hintLooksSecret(info: EditorInfo): Boolean {
        val hint = info.hintText
        if (!hint.isNullOrEmpty() && secretHint.containsMatchIn(hint)) return true
        val name = info.fieldName
        return !name.isNullOrEmpty() && secretHint.containsMatchIn(name)
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        curSelS = minOf(info.initialSelStart, info.initialSelEnd)
        curSelE = maxOf(info.initialSelStart, info.initialSelEnd)
        selAnchor = -1
        selFocus = -1

        composing.clear()
        dropPending()
        filterOn = false
        filterStrokes.clear()
        exactOn = false
        queryGen++
        candidates = emptyList()
        candidatesFor = ""
        layoutComposing = false
        selecting = false
        prevWord = null
        prevChinese = null
        assocKey = null
        main.removeCallbacks(assocClear)

        // 悬浮键盘按应用记忆:这个应用 / 游戏上次开了悬浮,这次还是悬浮、还在上次的位置
        var sizeChanged = false
        val appPkg = info.packageName
        if (!restarting || appPkg != KbSize.pkg) {
            val f0 = KbSize.floating
            val l0 = KbSize.leftFrac
            val b0 = KbSize.bottomDp
            val s0 = KbSize.scale
            val h0 = KbSize.heightDp
            val w0 = KbSize.widthFrac
            KbSize.pkg = appPkg
            KbSize.load(this)
            sizeChanged = f0 != KbSize.floating || l0 != KbSize.leftFrac || b0 != KbSize.bottomDp ||
                s0 != KbSize.scale || h0 != KbSize.heightDp || w0 != KbSize.widthFrac
        }
        refreshDiag()   // 首页的开关改了以后,下次键盘弹出就生效
        Haptics.enabled = DictConfig.haptic(applicationContext)
        readingOn = DictConfig.showReading(applicationContext)
        if (diag) AppLog.d("MyIme", "show restarting=$restarting pinyin=${pinyinEngine != null} stroke=${strokeEngine != null} " + editorDesc(info))
        if (!restarting) captureClipboardNow(fromListener = false)   // 切到别的输入法期间复制的内容,回来时补进历史

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStampCheck > 5000) {   // 连续切换输入框时不必每次都去查文件
            lastStampCheck = now
            val stamp = DictStore.stamp(applicationContext)
            if (stamp != loadedStamp) {   // 词库被下载 / 手动换过
                loadedStamp = stamp
                releaseDicts()
            }
        }

        val cls = effectiveInputClass(info.inputType)
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        secureField = false
        var uriField = false
        var forced: Mode? = null
        when (cls) {
            InputType.TYPE_CLASS_NUMBER -> {
                forced = Mode.NUMBER
                if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) secureField = true
            }
            InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> forced = Mode.NUMBER
            InputType.TYPE_CLASS_TEXT -> {
                if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                ) {
                    secureField = true
                    forced = Mode.ENGLISH
                } else if (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
                ) {
                    forced = Mode.ENGLISH
                } else if (variation == InputType.TYPE_TEXT_VARIATION_URI) {
                    // 浏览器首页的搜索框和地址栏常是合在一起的,既要搜中文也要输网址:
                    // 不强制英文,按我设置的默认(或上次用的)输入方式
                    uriField = true
                }
            }
        }

        // 应用把密码框报成普通文本的(提示文字写着「密码」等):也按密码框处理,不出候选、不学习、不翻译
        if (!secureField && hintLooksSecret(info)) {
            secureField = true
            if (cls == InputType.TYPE_CLASS_TEXT) forced = Mode.ENGLISH
        }

        // 英文补全只用在普通文本框;密码、网址、邮箱、数字框不用。应用声明"不要个性化学习"(无痕等)时不记录我的用词
        val noLearn = (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
        // 网页输入框(GPT 等)常带"不要建议"标记,但这只是应用的提示:候选栏照样给英文补全 / 联想,
        // 是否记录我的用词由下面的 allowLearn 单独控制:"不要建议"只是应用对系统键盘建议条的提示,不拦学习;
        // 只有密码框和"不要个性化学习"(无痕)才不记
        englishAssist = cls == InputType.TYPE_CLASS_TEXT && !secureField && forced != Mode.ENGLISH   // 网址/搜索合一的框也给英文补全(方便记单词)
        allowLearn = !secureField && !noLearn && DictConfig.learn(applicationContext)
        applyStrokeConfig()
        // 模糊音设置:每次弹出键盘读一次(SharedPreferences 在内存里),在设置页改了下次弹出就生效
        (pinyinEngine as? PinyinEngine)?.let {
            it.fuzzyMask = DictConfig.fuzzy(applicationContext)
            it.maxCandidates = DictConfig.candidates(applicationContext)
        }
        // 按键偏移校正、相邻键整句改正:每次弹出键盘读一次设置
        nearKeyWanted = DictConfig.nearKey(applicationContext)
        (pinyinEngine as? PinyinEngine)?.nearKeyOn = nearKeyWanted
        keyboardView?.setTouchBiasOn(DictConfig.touchBias(applicationContext))

        enterLabel = enterLabelFor(info)
        if (!restarting) {
            when (DictConfig.defaultMode(applicationContext)) {
                "pinyin" -> { textMode = Mode.PINYIN; chineseMode = Mode.PINYIN }
                "stroke" -> { textMode = Mode.STROKE; chineseMode = Mode.STROKE }
                "english" -> textMode = Mode.ENGLISH
            }
        }
        mode = forced ?: textMode
        shift = false       // 进入英文不默认大写
        shiftLock = false

        // 输入翻译:只在普通文本框里用;换了输入框就结束上一次翻译(译文留在原来的框里)
        transAllowed = cls == InputType.TYPE_CLASS_TEXT && !secureField && forced == null
        if (!restarting) {
            transReset(finishTarget = false)
            transPair = DictConfig.translatePair(applicationContext)
        }
        transOn = DictConfig.translateOn(applicationContext)
        transActive = transOn && transAllowed
        applyTransState()

        applyBoxSize()
        if (sizeChanged) {
            floatHandle?.refresh()
            inputRoot?.requestLayout()   // 让系统按新的悬浮状态 / 位置重算「哪里接收触摸」
        }
        keyboardView?.refresh()
        keyboardView?.refreshMotion()   // 气泡要不要跑动画:每次开始输入重读一次(系统关了动画就不跑)
        candidateBar?.refresh()
        candidateBar?.setComposing("")
        candidateBar?.setCandidates(emptyList(), animate = false)
        refreshLayout(animate = false)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        edgeQuietAt = 0L
        edgeQuietUser = false
        exitAdjust(save = false)
        if (pending.isNotEmpty()) currentInputConnection?.let { flushPending(it) }   // 选好还没上屏的词不丢
        dropPending()
        transReset(finishTarget = true)
        transUi()
        composing.clear()
        queryGen++
        applyCandidates("", emptyList())
        prevWord = null
        prevChinese = null
        assocKey = null
        main.removeCallbacks(assocClear)
        ioPool.execute { UserData.saveAll() }
    }

    /** 用户在应用里点别处移动了光标:丢弃我们这边的组合状态。 */
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd,
        )
        // 光标 / 选区位置:光标编辑页的「选择」靠它知道从哪里开始(系统本来就会回调,不额外耗电)。
        // 刚被我们自己挪过的 0.4 秒内的回调可能是旧的,不拿来重新定位
        curSelS = minOf(newSelStart, newSelEnd)
        curSelE = maxOf(newSelStart, newSelEnd)
        if (SystemClock.uptimeMillis() - lastSelSetAt > 400) {
            selAnchor = newSelStart
            selFocus = newSelEnd
        }
        if (transActive && transShown.isNotEmpty() && SystemClock.uptimeMillis() - lastOwnEditAt > 500 &&
            (candidatesStart < 0 || newSelEnd < candidatesStart || newSelEnd > candidatesEnd)
        ) {
            // 用户在应用里点了别处 / 译文被应用改掉:译文留在输入框里,翻译框里的原文放弃,不再往那里写
            transReset(finishTarget = false)
            transUi()
            refreshLayout(animate = false)   // 回车键上的「完成」标签收回去
        }
        if ((newSelStart != oldSelStart || newSelEnd != oldSelEnd) && SystemClock.uptimeMillis() - lastOwnEditAt > 500) {
            // 光标不是我们挪的:光标前的空格/刚改正的词不一定还是我们留下的那个
            softSpace = false
            autoFix = null
            lastSpaceAt = 0L
        }
        if (composing.isNotEmpty() && candidatesStart >= 0 &&
            (newSelEnd < candidatesStart || newSelEnd > candidatesEnd)
        ) {
            composing.clear()
            dropPending()
            queryGen++
            applyCandidates("", emptyList())
            prevWord = null
            prevChinese = null
            assocKey = null
            currentInputConnection?.finishComposingText()
        } else if ((newSelStart != oldSelStart || newSelEnd != oldSelEnd) &&
            SystemClock.uptimeMillis() - lastOwnEditAt > 500
        ) {
            // 不是我们自己改的、光标却变了。组合字母都不在输入框里(没有 candidatesStart 可比),这里一并处理
            if (composing.isNotEmpty()) {
                composing.clear()
                dropPending()
                queryGen++
                applyCandidates("", emptyList())
            }
            if (assocKey != null && composing.isEmpty()) breakAssoc()
        }
        // 上屏之后要不要自动大写:等输入框自己通知"文字/光标变了"再问它一次(这时它的内容是最新的),不在上屏的同一刻问
        if (capsPending) evalCaps()
    }

    // ------------------------------------------------------------ 按键分发

    override fun onKey(spec: KeySpec) {
        softSpaceNow = softSpace
        softSpace = false
        if (spec.type != ActionType.BACKSPACE) autoFix = null   // 只有紧跟着的那一下退格能还原
        if (spec.type != ActionType.SPACE) lastSpaceAt = 0L
        when (spec.type) {
            ActionType.CHAR -> typeChar(spec.value)
            ActionType.STROKE -> typeStroke(spec.value[0])
            ActionType.BACKSPACE -> backspace()
            ActionType.ENTER -> enter()
            ActionType.SPACE -> space()
            ActionType.LANG -> toggleLang()
            ActionType.METHOD -> switchMethod()
            ActionType.SEPARATOR -> typeSeparator()
            ActionType.FILTER -> toggleFilter()
            ActionType.EXACT -> toggleExact()
            ActionType.SYMBOL -> when (spec.value) {
                "symbol" -> gotoPage(Mode.SYMBOL)
                "number" -> gotoPage(Mode.NUMBER)
                else -> leavePage()
            }
            ActionType.SHIFT -> {
                // 小写 → 锁定大写 → 下一个字母大写(打一个就自动变回小写) → 小写
                if (!shift) {
                    shift = true
                    shiftLock = true
                } else if (shiftLock) {
                    shiftLock = false
                } else {
                    shift = false
                }
                refreshLayout(animate = false)
            }
            ActionType.EDIT -> onEdit(spec.value)
        }
    }

    /**
     * 新的一段拼音输入开始时读一次光标前面紧挨着的中文(最多 8 个字),给拼音候选按上文排序用(见 PinyinEngine.cursorCtx)。
     * 一段输入只读这一次,不是每个键都读;不记录输入的字的地方(allowLearn 为假)、翻译框开着时不读。
     */
    private fun readCursorCtx(ic: InputConnection) {
        val eng = pinyinEngine as? PinyinEngine ?: return
        if (!allowLearn || transActive) {
            eng.cursorCtx = null
            return
        }
        val s = try {
            ic.getTextBeforeCursor(8, 0)
        } catch (e: Exception) {
            null
        }
        if (s == null) {
            eng.cursorCtx = null
            return
        }
        var i = s.length
        while (i > 0 && s[i - 1].code in 0x4E00..0x9FFF) i--
        eng.cursorCtx = s.substring(i)
    }

    private fun typeChar(t: String) {
        val ic = currentInputConnection ?: return
        if (mode == Mode.PINYIN && t.length == 1 && t[0] in 'a'..'z') {
            if (composing.isEmpty()) {
                resetFilter()   // 新的一段输入,上一段留下的筛选不带过来
                readCursorCtx(ic)
            }
            if (chunkSel >= 0 && editChunkCode(t[0])) return   // 点中了一个词块:打的字母接在这一块拼音后面,只改这一块
            lastOwnEditAt = SystemClock.uptimeMillis()   // 正在打字:这段时间网页迟到的光标回调不能清掉预览条里的词
            val before = composing.length
            composing.append(t)
            noteLean(before)
            showComposing()
            requery()
            return
        }
        if (englishActive()) {
            val ch = if (t.length == 1) t[0] else ' '
            val isLetter = ch.isLetter()   // 含带重音的字母(长按 e 出的 é 等),和前面的字母连成一个词
            if (isLetter || (ch == '\'' && composing.isNotEmpty())) {
                main.removeCallbacks(assocClear)
                lastOwnEditAt = SystemClock.uptimeMillis()   // 同上
                val before = composing.length
                composing.append(t)
                noteLean(before)
                showComposing()
                requery()
                afterCommit()
                return
            }
        }
        ic.beginBatchEdit()
        if (englishActive() && composing.isNotEmpty() && t.length == 1 && t[0].isDigit()) {
            // 词后面紧跟数字(mp3、v2):前面的字母原样上屏,不自动改正
            commitEnglishWord(ic, auto = false, trailing = "")
            clearCandidates()
        } else {
            flushComposition(ic)
        }
        // 点候选后自动补的空格还在:接着打标点,把那个空格吃掉(word , → word,)
        if (englishActive() && softSpaceNow && t.length == 1 && t[0] in ",.!?;:)") {
            val b = ic.getTextBeforeCursor(1, 0)
            if (b != null && b.length == 1 && b[0] == ' ') ic.deleteSurroundingText(1, 0)
        }
        commitTo(ic, t)
        // 刚在这个标点前自动改正了词:标点也算进还原的范围
        if (t.length == 1 && !t[0].isLetterOrDigit()) autoFix?.let { it.tail += t }
        ic.endBatchEdit()
        if (mode != Mode.ENGLISH) breakAssoc()
        if (mode == Mode.ENGLISH) {
            // 打了标点/数字:联想断开
            prevWord = null
            main.removeCallbacks(assocClear)
            clearCandidates()
        }
        afterCommit()
    }

    private fun typeStroke(c: Char) {
        if (mode == Mode.PINYIN) {
            // 拼音里「笔筛」开着时,五个笔画键打的是筛选用的笔画,不进拼音
            if (!filterActive() || c !in "hspnz" || filterStrokes.length >= FILTER_MAX) return
            filterStrokes.append(c)
            requery()
            return
        }
        if (mode != Mode.STROKE) return
        if (composing.isEmpty()) resetFilter()   // 新的一段输入,上一段留下的「整字」不带过来
        composing.append(c)
        showComposing()
        requery()
    }

    /** 笔画页字形偏好(简体优先 / 繁体优先):词库加载好时和每次弹出键盘时更新一次。 */
    @Volatile private var tradReady = false   // 设置读过一次才开始转(没读之前不转,免得用了默认值)
    @Volatile private var tradOn = false   // 繁体优先的缓存值:每次出候选都读设置文件太浪费,只在这里更新
    private fun applyStrokeConfig() {
        tradOn = DictConfig.strokeTradFirst(applicationContext)
        tradReady = true
        val t = tradOn
        worker.execute { TradConv.warm(t) }   // 转换表在后台线程提前装好
        (strokeEngine as? StrokeEngine)?.tradFirst = tradOn
        refreshTradKey()
    }

    /** 功能页「简 / 繁」键:默认简体优先;点一下变繁体优先,整格变色。 */
    private fun refreshTradKey() {
        val trad = DictConfig.strokeTradFirst(applicationContext)
        settingsPanel?.setItemText(
            SettingsPanelView.ID_TRAD,
            if (trad) "繁" else "简",
            if (trad) "繁体优先" else "简体优先",
        )
        settingsPanel?.accentIds = setOfNotNull(
            if (KbSize.floating) SettingsPanelView.ID_FLOAT else null,
            if (trad) SettingsPanelView.ID_TRAD else null,
            if (readingOn) SettingsPanelView.ID_READING else null,   // 显示读音开着:整格变蓝
        )
    }

    // ------------------------------------------------------------ 拼音里的笔画筛选

    /** 笔筛开着(只在拼音、正在打字时才算)。 */
    private fun filterActive() = filterOn && mode == Mode.PINYIN && composing.isNotEmpty()

    /** 笔筛开着而且已经打了笔画:这时候选要按笔画筛。 */
    private fun filterQueryOn() = filterActive() && filterStrokes.isNotEmpty()

    /** 当前候选对应的查询键:拼音,有笔画筛选时再加上笔画。候选是不是过期,拿它比,而不是只比拼音。 */
    private fun queryKey(): String {
        var k = composing.toString()
        if (filterQueryOn()) k = k + '\u0001' + filterStrokes
        if (exactActive()) k += '\u0002'
        return k
    }

    /** 笔画页里「整字」开着(只在笔画页、正在打字时才算)。 */
    private fun exactActive() = exactOn && mode == Mode.STROKE && composing.isNotEmpty()

    /** 「整字」键:开 / 关,立刻按新的规则重查。 */
    private fun toggleExact() {
        if (mode != Mode.STROKE || composing.isEmpty()) return
        exactOn = !exactOn
        refreshLayout(animate = false)
        requery()
    }

    /** 筛选复位(笔筛关掉、笔画清空)。本来就没开就什么都不做。 */
    private fun resetFilter() {
        if (!filterOn && filterStrokes.isEmpty() && !exactOn) return
        filterOn = false
        filterStrokes.clear()
        exactOn = false
        refreshLayout(animate = false)
    }

    /** 「笔筛」键:开 / 关。开的时候才去加载笔画词库(没加载过才读;读完会自动重查一次),不用就不占内存、不耗电。 */
    private fun toggleFilter() {
        if (mode != Mode.PINYIN || composing.isEmpty()) return
        if (filterOn) {
            val had = filterStrokes.isNotEmpty()
            filterOn = false
            filterStrokes.clear()
            refreshLayout(animate = false)
            if (had) requery() else onComposingChanged()
        } else {
            filterOn = true
            val se = strokeEngine as? StrokeEngine
            if (se != null) {
                loader.execute { se.prepareFilter() }   // 笔画词库已经在内存里:只把反查索引在后台建好
            } else {
                loadKind(KIND_STROKE)                   // 还没读:读完会顺便建索引,并自动重查一次
            }
            refreshLayout(animate = false)
            onComposingChanged()
        }
    }

    /** 候选栏上方的预览:拼音;笔筛开着时后面跟「 ｜」和已打的笔画。输入框里的组合区仍只有拼音。 */
    private fun previewText(): String {
        val disp = displayComposing()
        val prefixLen = if (pending.isEmpty()) 0 else pending.length + 1   // 已选的词 + 一个空格
        if (prefixLen > 0 && previewDone.isNotEmpty()) previewDone = IntArray(previewDone.size) { previewDone[it] + prefixLen }
        val base = if (pending.isEmpty()) disp else pending.toString() + " " + disp
        if (exactActive()) return "$base ｜整字"
        if (!filterActive()) return base
        val sb = StringBuilder(base).append(" ｜")
        for (c in filterStrokes) sb.append(strokeGlyph(c))
        return sb.toString()
    }

    /** 把预览交给候选栏;点中了一个词块时,顺便告诉它这一块的拼音在预览里的位置(高亮 + 光标)。 */
    private fun pushPreview() {
        val base = previewText()   // 拼音时会顺便算出 previewMap(输入串字符 → 预览串位置)
        var from = -1
        var to = -1
        val r = chunkRange()
        val map = previewMap
        if (r != null && mode == Mode.PINYIN && map != null && r[1] <= composing.length && r[1] > r[0]) {
            val prefix = if (pending.isEmpty()) 0 else pending.length + 1   // previewText 里已选的词 + 一个空格
            from = prefix + map[r[0]]
            to = prefix + (previewEnd?.get(r[1] - 1) ?: (map[r[1] - 1] + 1))
        }
        // 拼错时:打错的字母按第几处错标颜色(预览串位置 = 已选词前缀 + previewMap)
        var errs = NO_INTS
        val fx = if (mode == Mode.PINYIN && map != null) hintFixNow() else null
        if (fx != null && map != null) {
            val typed = composing.toString()
            val al = alignFor(typed, fx)
            val prefix = if (pending.isEmpty()) 0 else pending.length + 1
            val l = ArrayList<Int>()
            for (k in typed.indices) {
                val g = al.typed[k]
                if (g < 0 || k >= map.size) continue
                val pos = prefix + map[k]
                l.add(pos); l.add(pos + 1); l.add(g)
            }
            if (l.isNotEmpty()) errs = l.toIntArray()
        }
        candidateBar?.setComposing(base, from, to, previewDone, errs)
    }

    private var alignKey = ""
    private var alignRes: FuzzyKey.Align? = null

    /** 打的和改正后的逐字对应(每一处错在哪)。同一对只算一次。 */
    private fun alignFor(typed: String, fix: String): FuzzyKey.Align {
        val k = typed + "\u0001" + fix
        val r = alignRes
        if (r != null && k == alignKey) return r
        val n = FuzzyKey.align(typed, fix)
        alignKey = k
        alignRes = n
        return n
    }

    /** 候选行最左边的「改正拼音」(gui qiu):有改正写法就按音节分开,错的字母标上和预览里同样的颜色;没有就去掉。 */
    private fun pushFixChip() {
        val bar = candidateBar ?: return
        val fx = hintFixNow()
        if (fx == null) {
            bar.setFixChip(null, NO_INTS)
            return
        }
        val al = alignFor(composing.toString(), fx)
        val sb = StringBuilder(fx.length + 4)
        val cols = ArrayList<Int>(fx.length + 4)
        val ends = Syllabary.segment(fx)
        if (ends == null) {
            for (k in fx.indices) { sb.append(fx[k]); cols.add(al.fix[k]) }
        } else {
            var from = 0
            for (e in ends) {
                if (sb.isNotEmpty()) { sb.append(' '); cols.add(-1) }
                for (k in from until e) { sb.append(fx[k]); cols.add(al.fix[k]) }
                from = e
            }
        }
        bar.setFixChip(sb.toString(), cols.toIntArray())
    }

    /** 分词键:在拼音输入里插入音节边界。 */
    private fun typeSeparator() {
        if ((mode != Mode.PINYIN && mode != Mode.STROKE) || composing.isEmpty()) return
        if (composing[composing.length - 1] == '\'') return
        // 笔画页里是「分字」:一个词的每个字各打一段笔画,按它隔开,组词要用拼音词库(没加载过才读,读完自动重查)
        if (mode == Mode.STROKE) loadKind(KIND_PINYIN)
        composing.append('\'')
        showComposing()
        requery()
    }

    private fun backspace() {
        if (filterActive()) {
            // 笔筛开着:先退掉打的笔画,笔画退完了再退一下就关掉笔筛(拼音不动)
            if (filterStrokes.isNotEmpty()) {
                filterStrokes.deleteCharAt(filterStrokes.length - 1)
                requery()
            } else {
                filterOn = false
                refreshLayout(animate = false)
                onComposingChanged()
            }
            return
        }
        if (composing.isNotEmpty()) {
            if (chunkSel >= 0 && editChunkCode(null)) return   // 点中了一个词块:退格只退这一块拼音的最后一个字母
            val goneChar = composing[composing.length - 1]
            val gonePos = composing.length - 1
            composing.deleteCharAt(composing.length - 1)
            noteDeleted(goneChar, gonePos)
            if (composing.isEmpty() && pickStack.isNotEmpty()) undoLastPick()
            showComposing()
            requery()
            if (mode == Mode.ENGLISH) afterCommit()
        } else {
            if (mode == Mode.ENGLISH && undoAutoFix()) return
            if (mode == Mode.ENGLISH) {
                prevWord = null
                main.removeCallbacks(assocClear)
                clearCandidates()
            } else {
                breakAssoc()
            }
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            afterCommit()
        }
    }

    /**
     * 刚自动改正完(空格 / 标点触发)马上按退格:把改正后的词(连同后面的空格或标点)删掉,
     * 换回原来打的字母,放回组合区继续编辑,且这次不再自动改正。光标前的文字对不上就不处理,当普通退格。
     */
    private fun undoAutoFix(): Boolean {
        val fx = autoFix ?: return false
        autoFix = null
        val ic = currentInputConnection ?: return false
        val want = fx.fixed + fx.tail
        val before = ic.getTextBeforeCursor(want.length, 0)?.toString()
        if (before != want) return false
        ic.beginBatchEdit()
        lastOwnEditAt = SystemClock.uptimeMillis()
        ic.deleteSurroundingText(want.length, 0)
        composing.clear()
        composing.append(fx.typed)
        noAutoWord = fx.typed
        showComposing()
        ic.endBatchEdit()
        requery()
        afterCommit()
        return true
    }

    private fun space() {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        // 双击空格:把刚打的那个空格换成「. 」(前一个字符得是字母或数字)
        if (englishActive() && composing.isEmpty() && lastSpaceAt != 0L && now - lastSpaceAt < 450L) {
            val b = ic.getTextBeforeCursor(2, 0)
            if (b != null && b.length == 2 && b[1] == ' ' && b[0].isLetterOrDigit()) {
                ic.beginBatchEdit()
                ic.deleteSurroundingText(1, 0)
                commitTo(ic, ". ")
                ic.endBatchEdit()
                lastSpaceAt = 0L
                prevWord = null
                main.removeCallbacks(assocClear)
                clearCandidates()
                afterCommit()
                return
            }
        }
        if (mode == Mode.ENGLISH) lastSpaceAt = now
        if (composing.isNotEmpty() && mode == Mode.ENGLISH) {
            ic.beginBatchEdit()
            commitEnglishWord(ic, auto = true, trailing = " ")
            ic.endBatchEdit()
            showNextWords()
            afterCommit()
            return
        }
        if (composing.isNotEmpty()) {
            ic.beginBatchEdit()
            val c = bestCandidate()
            if (c == null) {
                if (mode == Mode.PINYIN) pending.append(composing)
                flushPending(ic)
                if (mode != Mode.PINYIN) commitTo(ic, "")
                composing.clear()
                prevChinese = null
                assocKey = null
            } else {
                learnChinese(c)
                if (mode == Mode.PINYIN) holdPick(c) else commitTo(ic, c.text)
                noteChineseCommit(c.text, false)
                composing.delete(0, c.consumed.coerceIn(1, composing.length))
                if (composing.isEmpty()) flushPending(ic)
                afterPick()
                // 拼音:空格把整句剩下的部分也按最佳候选一起上屏
                if (mode == Mode.PINYIN && composing.isNotEmpty()) flushComposition(ic)
                if (composing.isNotEmpty()) showComposing()
            }
            ic.endBatchEdit()
            afterChineseCommit()
            return
        }
        commitTo(ic, " ")
        if (mode == Mode.ENGLISH) {
            prevWord = null
            main.removeCallbacks(assocClear)
            clearCandidates()
        } else {
            breakAssoc()
        }
        afterCommit()
    }

    private fun enter() {
        if (transActive && composing.isEmpty()) {
            if (transBuf.isEmpty()) {
                // 翻译框里没有字:回车 / 搜索 / 发送 照常作用在目标输入框上
                transBypass = true
                try {
                    enterNormal()
                } finally {
                    transBypass = false
                }
            } else {
                transFinish()   // 回车键此时显示「完成」
            }
            return
        }
        enterNormal()
    }

    private fun enterNormal() {
        val ic = currentInputConnection ?: return
        if (composing.isNotEmpty() && mode != Mode.ENGLISH) {
            ic.beginBatchEdit()
            flushRaw(ic)
            ic.endBatchEdit()
            return
        }
        if (mode == Mode.ENGLISH) {
            // 英文:先把正在打的词上屏,再执行回车动作;联想断开
            if (composing.isNotEmpty()) {
                ic.beginBatchEdit()
                commitEnglishWord(ic, auto = false, trailing = "")
                ic.endBatchEdit()
            }
            prevWord = null
            main.removeCallbacks(assocClear)
            clearCandidates()
        }
        if (mode != Mode.ENGLISH) breakAssoc()
        val info = currentInputEditorInfo
        val options = info?.imeOptions ?: 0
        val action = options and EditorInfo.IME_MASK_ACTION
        val noAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (info == null || noAction ||
            action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        } else {
            ic.performEditorAction(action)
        }
        afterCommit()
    }

    // ------------------------------------------------------------ 页面切换

    private fun flushRawNow() {
        currentInputConnection?.let { ic ->
            ic.beginBatchEdit()
            flushRaw(ic)
            ic.endBatchEdit()
        }
    }

    /** 中/英:在最近用的中文方式和英文之间切换。 */
    private fun toggleLang() {
        if (secureField) return
        if (mode != Mode.PINYIN && mode != Mode.STROKE && mode != Mode.ENGLISH) return
        flushRawNow()
        if (mode == Mode.ENGLISH) {
            textMode = chineseMode
        } else {
            chineseMode = mode
            textMode = Mode.ENGLISH
        }
        mode = textMode
        shift = false
        shiftLock = false
        refreshLayout(animate = true)
    }

    /** 拼音 ↔ 笔画。 */
    private fun switchMethod() {
        if (secureField) return
        if (mode != Mode.PINYIN && mode != Mode.STROKE) return
        flushRawNow()
        val next = if (mode == Mode.STROKE) Mode.PINYIN else Mode.STROKE
        chineseMode = next
        textMode = next
        mode = next
        refreshLayout(animate = true)
    }

    private fun gotoPage(target: Mode) {
        flushRawNow()
        selecting = false
        mode = target
        refreshLayout(animate = true)
        if (target == Mode.SETTINGS) refreshCharCount()
    }

    /** 功能页标题旁边的「已用过不同汉字 N 个」:每次打开功能页在后台线程算一次(读几张表,几毫秒到几十毫秒),算完再显示。上次的数先留着,不闪。 */
    private fun refreshCharCount() {
        val app = applicationContext
        ioPool.execute {
            val n = try {
                UserData.absorbChars(app)
            } catch (e: Exception) {
                return@execute
            }
            main.post { settingsPanel?.headerInfo = "已用过不同汉字 $n 个" }
        }
    }

    private fun leavePage() {
        selecting = false
        mode = if (secureField) Mode.ENGLISH else textMode
        shift = false
        shiftLock = false
        refreshLayout(animate = true)
    }

    private fun onTool(tool: Int) {
        when (tool) {
            CandidateBarView.TOOL_SETTINGS -> {
                if (mode == Mode.SETTINGS) leavePage() else gotoPage(Mode.SETTINGS)
            }
            CandidateBarView.TOOL_SWITCH_IME -> {
                if (mode == Mode.KEYBOARD) leavePage() else gotoPage(Mode.KEYBOARD)
            }
            CandidateBarView.TOOL_EMOJI -> {
                if (mode == Mode.EMOJI) leavePage() else gotoPage(Mode.EMOJI)
            }
            CandidateBarView.TOOL_EDIT -> {
                if (mode == Mode.EDIT) leavePage() else gotoPage(Mode.EDIT)
            }
            CandidateBarView.TOOL_CLIPBOARD -> {
                if (mode == Mode.CLIPBOARD) leavePage() else gotoPage(Mode.CLIPBOARD)
            }
            CandidateBarView.TOOL_HIDE -> requestHideSelf(0)
        }
    }

    // ------------------------------------------------------------ 光标编辑页

    private fun sendKey(code: Int, meta: Int = 0) {
        val ic = currentInputConnection ?: return
        val t = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta))
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, meta))
    }

    /** 光标编辑页:翻译开着时也是直接编辑目标输入框(里面的译文),不进翻译框。 */
    private fun onEdit(v: String) {
        transBypass = transActive
        try {
            onEditInner(v)
        } finally {
            transBypass = false
        }
    }

    // 选择状态:selAnchor 是起点(不动),selFocus 是跟着方向键走的那一端(都是输入框里的绝对位置)
    private var selAnchor = -1
    private var selFocus = -1
    private var curSelS = -1          // 系统最近一次告诉我们的选区(已排好序)
    private var curSelE = -1
    private var lastSelSetAt = 0L

    private fun onEditInner(v: String) {
        val ic = currentInputConnection ?: return
        val meta = if (selecting) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
        when (v) {
            "tab" -> docStart(ic)   // 原来的 Tab 键:现在是「页首」,跳到整段文字的开头(选择状态下 = 一路选到开头)
            "copy" -> copySelection(ic, cut = false)
            "paste" -> pasteLatest()
            "cut" -> copySelection(ic, cut = true)
            "all" -> ic.performContextMenuAction(android.R.id.selectAll)
            "up" -> if (!(selecting && extendSelection(ic, "up"))) sendKey(KeyEvent.KEYCODE_DPAD_UP, meta)
            "down" -> if (!(selecting && extendSelection(ic, "down"))) sendKey(KeyEvent.KEYCODE_DPAD_DOWN, meta)
            "left" -> if (!(selecting && extendSelection(ic, "left"))) sendKey(KeyEvent.KEYCODE_DPAD_LEFT, meta)
            "right" -> if (!(selecting && extendSelection(ic, "right"))) sendKey(KeyEvent.KEYCODE_DPAD_RIGHT, meta)
            "home" -> if (!(selecting && extendSelection(ic, "home"))) sendKey(KeyEvent.KEYCODE_MOVE_HOME, meta)
            "end" -> if (!(selecting && extendSelection(ic, "end"))) sendKey(KeyEvent.KEYCODE_MOVE_END, meta)
            "del" -> sendKey(KeyEvent.KEYCODE_FORWARD_DEL)
            "select" -> {
                selecting = !selecting
                if (selecting) {
                    // 从当前光标(或已有的选区)开始选
                    selAnchor = curSelS
                    selFocus = curSelE
                }
                refreshLayout(animate = false)
            }
            "back" -> leavePage()
        }
    }

    /**
     * 编辑页的复制 / 剪切。
     *  - 开关开:用 getSelectedText 读出选中的文字,直接存进输入法历史,不碰系统剪贴板;剪切再删掉选区。
     *  - 开关关,或者读不到文字(密码框、部分网页和自绘编辑器)、超过长度上限:让 app 自己复制 / 剪切,
     *    系统剪贴板里有这段内容(开关开时随后会被收进历史并清空)。
     */
    private fun copySelection(ic: InputConnection, cut: Boolean) {
        if (clipWipe && !secureField) {
            val text = try {
                ic.getSelectedText(0)?.toString()
            } catch (e: Exception) {
                null
            }
            if (text != null && text.isNotBlank() && text.length <= MAX_CLIP_CHARS) {
                addClip(text)
                if (cut) sendKey(KeyEvent.KEYCODE_DEL)
                return
            }
        }
        ic.performContextMenuAction(if (cut) android.R.id.cut else android.R.id.copy)
    }

    /**
     * 编辑页「粘贴」键。先看系统剪贴板里现在有没有文字,有就直接输出——这样输入法没收进历史的内容也能粘:
     * 密码管理器 / 谷歌验证器标了「敏感」的验证码(我们不存历史、也不清空),以及别的没收进来的内容。
     * 这里读出来只输出,不存进历史、不记日志。系统剪贴板是空的(被清空了),才粘输入法历史里最新的一条。
     * 读系统剪贴板不看敏感标记、也不限字数:是用户亲手点「粘贴」要粘的,和被动收进历史是两回事。
     */
    private fun pasteLatest() {
        val sys = try {
            val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            if (clip != null && clip.itemCount > 0 && clip.description.hasMimeType("text/*")) {
                clip.getItemAt(0).coerceToText(this)?.toString()
            } else null
        } catch (e: Exception) {
            null   // 读不到(例如不是默认输入法)就退回历史
        }
        if (!sys.isNullOrEmpty()) {
            pasteFromHistory(sys)   // 名字叫 FromHistory,其实只是 commitText + 失败提示
            return
        }
        clips.firstOrNull()?.let { pasteFromHistory(it) }
    }

    /** 把输入法历史里的一条输出到输入框。失败(没有输入连接,或 commitText 返回失败)弹提示,返回 false。 */
    private fun pasteFromHistory(text: String): Boolean {
        val ok = try {
            currentInputConnection?.commitText(text, 1) == true
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            android.widget.Toast.makeText(
                this,
                "这里无法用输入法粘贴。可以在剪贴板页顶部关掉「清空系统剪贴板」,再重新复制。",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
        return ok
    }

    private fun setSel(ic: InputConnection, anchor: Int, focus: Int) {
        selAnchor = anchor
        selFocus = focus
        lastSelSetAt = SystemClock.uptimeMillis()
        curSelS = minOf(anchor, focus)
        curSelE = maxOf(anchor, focus)
        ic.setSelection(anchor, focus)
    }

    /** 「页首」:光标跳到整段文字最前面;选择状态下保持起点不动,一路选到最前面。 */
    private fun docStart(ic: InputConnection) {
        if (selecting && selAnchor >= 0) setSel(ic, selAnchor, 0) else setSel(ic, 0, 0)
    }

    /**
     * 选择状态下方向键直接改选区(setSelection),不再靠「按住 Shift 发方向键」(很多应用不认)。
     *  - 左 / 右:选区的活动端挪一个字;上 / 下:挪一行(落在上 / 下一行的同一列,行短就到行尾)
     *  - 开头 / 末尾:活动端挪到本行开头 / 末尾
     * 只在点按时读光标附近各 2000 字,没有定时、没有轮询;读不到文字(应用不支持)时返回 false,走原来的发按键。
     */
    private fun extendSelection(ic: InputConnection, dir: String): Boolean {
        val anchor = selAnchor
        val focus = selFocus
        if (anchor < 0 || focus < 0) return false
        val s = minOf(anchor, focus)
        val e = maxOf(anchor, focus)
        if (e - s > 8000) return false
        val before = ic.getTextBeforeCursor(2000, 0) ?: return false
        val mid = if (e > s) (ic.getSelectedText(0) ?: return false) else ""
        if (mid.length != e - s) return false   // 我们记的位置和输入框对不上,别乱挪
        val after = ic.getTextAfterCursor(2000, 0) ?: return false
        val base = s - before.length
        val t = StringBuilder(before.length + mid.length + after.length).append(before).append(mid).append(after).toString()
        val lf = focus - base
        if (lf < 0 || lf > t.length) return false
        val lineStart = t.lastIndexOf('\n', lf - 1) + 1
        val col = lf - lineStart
        var nf = lf
        when (dir) {
            "left" -> {
                if (lf > 0) {
                    nf = lf - 1
                    if (nf > 0 && Character.isLowSurrogate(t[nf]) && Character.isHighSurrogate(t[nf - 1])) nf--
                }
            }
            "right" -> {
                if (lf < t.length) {
                    nf = lf + 1
                    if (nf < t.length && Character.isLowSurrogate(t[nf]) && Character.isHighSurrogate(t[nf - 1])) nf++
                }
            }
            "home" -> nf = lineStart
            "end" -> {
                val le = t.indexOf('\n', lf)
                nf = if (le < 0) t.length else le
            }
            "up" -> {
                if (lineStart == 0) {
                    if (base > 0) return false     // 这一行太长,上一行不在读到的范围里
                    nf = 0
                } else {
                    val prevEnd = lineStart - 1
                    val prevStart = t.lastIndexOf('\n', prevEnd - 1) + 1
                    if (prevStart == 0 && base > 0) return false
                    nf = prevStart + minOf(col, prevEnd - prevStart)
                }
            }
            "down" -> {
                val le = t.indexOf('\n', lf)
                if (le < 0) {
                    nf = t.length
                } else {
                    val nextStart = le + 1
                    val ne = t.indexOf('\n', nextStart)
                    val nextEnd = if (ne < 0) t.length else ne
                    nf = nextStart + minOf(col, nextEnd - nextStart)
                }
            }
        }
        if (nf != lf) setSel(ic, anchor, base + nf)
        return true
    }

    // ------------------------------------------------------------ 组合与候选

    private fun currentEngine(): Engine? = when (mode) {
        Mode.PINYIN -> pinyinEngine
        Mode.STROKE -> strokeEngine
        Mode.ENGLISH -> if (englishAssist) englishEngine else null
        else -> null
    }

    private fun displayComposing(): String {
        previewMap = null
        previewEnd = null
        previewDone = NO_INTS
        return when (mode) {
            Mode.STROKE -> composing.map { strokeGlyph(it) }.joinToString("")
            Mode.PINYIN -> completedComposing() ?: spacedComposing()
            else -> composing.toString()
        }
    }

    /** spacedComposing 生成的预览串里,输入串第 k 个字符在预览串里的位置(最后一项是预览串长度);不是拼音预览时为 null。 */
    private var previewMap: IntArray? = null

    /** 预览串里输入串第 k 个字符「所在这一格」的结束位置(高亮一块时要盖到自动补的字母);null = 用 previewMap[k] + 1。 */
    private var previewEnd: IntArray? = null

    /** 预览串里「自动补上的字母」的范围(开始, 结束, 开始, 结束 …),候选栏用颜色标出来。 */
    private var previewDone: IntArray = NO_INTS

    /**
     * 拼音预览(整句已经切成词块、读音也算好了时):每个字对应的拼音一格,打了的字母照写,没打的自动补上并带声调,
     * 补上的部分记在 previewDone 里(只打 s 的「世」显示 shì,hì 用颜色标出来)。
     * 词块还没出来 / 读音还没算好 / 字母对不上的块,按原来的方式一格一格分开显示。对不上整体就返回 null。
     */
    private fun completedComposing(): String? {
        val ce = chunkEdit ?: return null
        if (ce.size() == 0) return null
        val s = composing
        val n = s.length
        var letters = 0
        for (c in s) if (c != '\'') letters++
        var total = 0
        for (i in 0 until ce.size()) total += ce.get(i).code.length
        if (total != letters) return null   // 输入刚变、词块还没跟上
        val lens = ArrayList<Int>()
        val texts = ArrayList<String?>()
        val dones = ArrayList<Int>()
        for (i in 0 until ce.size()) {
            val it = ce.get(i)
            var ok = false
            if (!it.raw) {
                val rd = chunkReadCache[it.text + "\u0001" + it.code]
                if (!rd.isNullOrEmpty()) {
                    val syl = rd.split(' ')
                    if (syl.size == it.text.length) ok = alignChunk(it.code, syl, lens, texts, dones)
                }
            }
            if (!ok) plainPieces(it.code, lens, texts, dones)
        }
        val sb = StringBuilder(n * 2)
        val map = IntArray(n + 1)
        val end = IntArray(n + 1)
        val doneList = ArrayList<Int>()
        var ci = 0
        fun apostrophes() {   // 分词符自己占一格
            while (ci < n && s[ci] == '\'') {
                if (sb.isNotEmpty()) sb.append(' ')
                map[ci] = sb.length
                sb.append('\'')
                end[ci] = sb.length
                ci++
            }
        }
        for (k in lens.indices) {
            apostrophes()
            val m = lens[k]
            if (sb.isNotEmpty()) sb.append(' ')
            val st = sb.length
            val idx = IntArray(m)
            var t = 0
            while (t < m && ci < n) {
                if (s[ci] == '\'') { map[ci] = st; end[ci] = st; ci++; continue }   // 夹在一格中间的分词符
                idx[t++] = ci
                ci++
            }
            if (t < m) return null
            val shown = texts[k] ?: String(CharArray(m) { s[idx[it]] })
            sb.append(shown)
            val en = sb.length
            for (q in 0 until m) {
                map[idx[q]] = st + minOf(q, shown.length - 1)
                end[idx[q]] = if (q == m - 1) en else minOf(st + q + 1, en)
            }
            val d = dones[k]
            if (d in 0 until shown.length) { doneList.add(st + d); doneList.add(en) }
        }
        apostrophes()
        map[n] = sb.length
        end[n] = sb.length
        previewMap = map
        previewEnd = end
        previewDone = if (doneList.isEmpty()) NO_INTS else doneList.toIntArray()
        return sb.toString()
    }

    /**
     * 一个词块的拼音对到每个字:打的字母按顺序分给每个字(取能对上这个字读音开头的最长一段),
     * 没打完的字显示完整带声调的读音(没打的部分记下位置)。对不上(模糊音、字母多余)返回 false,什么都不加。
     */
    private fun alignChunk(code: String, syl: List<String>, lens: MutableList<Int>, texts: MutableList<String?>, dones: MutableList<Int>): Boolean {
        val k = syl.size
        val total = code.length
        val tl = ArrayList<Int>(k)
        val tt = ArrayList<String?>(k)
        val td = ArrayList<Int>(k)
        var p = 0
        for (j in 0 until k) {
            val maxLen = total - p - (k - j - 1)
            if (maxLen < 1) return false
            val plain = ToneMap.plain(syl[j]).lowercase()
            if (plain.length != syl[j].length) return false
            var l = minOf(maxLen, plain.length)
            while (l >= 1 && !code.regionMatches(p, plain, 0, l)) l--
            if (l >= 1) {
                tl.add(l); tt.add(syl[j]); td.add(if (l < syl[j].length) l else -1)
                p += l
            } else {
                tl.add(1); tt.add(null); td.add(-1)   // 对不上读音开头(模糊音等):这个字只显示打的字母
                p += 1
            }
        }
        if (p != total) return false
        lens.addAll(tl); texts.addAll(tt); dones.addAll(td)
        return true
    }

    /** 没有读音可补的块(拼音块、符号、读音还没算好):和原来一样,能切成音节的按音节分,切不开的一个字母一格。 */
    private fun plainPieces(code: String, lens: MutableList<Int>, texts: MutableList<String?>, dones: MutableList<Int>) {
        val ends = Syllabary.segment(code)
        if (ends != null) {
            var from = 0
            for (e in ends) {
                lens.add(e - from); texts.add(null); dones.add(-1)
                from = e
            }
        } else {
            var k = 0
            while (k < code.length) {
                var len = minOf(Syllabary.MAX_LEN, code.length - k)
                while (len > 1 && !Syllabary.isSyllable(code.substring(k, k + len))) len--
                lens.add(len); texts.add(null); dones.add(-1)
                k += len
            }
        }
    }

    /**
     * 拼音预览:打的字母分开显示,不挤成一串。能切成音节的按音节分(wobuzidao → wo bu zi dao),
     * 切不开的(简拼 qws、wozgr)能认出音节的认音节、认不出的一个字母一格(q w s、wo z g r)。分词符 ' 原样保留,左右也留空。
     * 同时记下输入串每个字符在预览串里的位置(previewMap),点中词块时预览里高亮它的拼音用。
     */
    private var spacedSrc: String? = null
    private var spacedOut = ""
    private var spacedMap: IntArray? = null

    private fun spacedComposing(): String {
        val s = composing
        val n = s.length
        // 一次按键会触发好几次预览刷新,输入串没变就直接用上次的结果,不重新切音节
        val last = spacedSrc
        if (last != null && last.length == n && last.contentEquals(s)) {
            previewMap = spacedMap
            return spacedOut
        }
        val map = IntArray(n + 1)
        val sb = StringBuilder(n * 2)
        var i = 0
        fun token(a: Int, b: Int) {   // 输入串 [a, b) 放成一格
            if (sb.isNotEmpty()) sb.append(' ')
            val d = sb.length
            for (k in a until b) map[k] = d + (k - a)
            sb.append(s, a, b)
        }
        while (i < n) {
            if (s[i] == '\'') {
                token(i, i + 1)
                i++
                continue
            }
            var j = i
            while (j < n && s[j] != '\'') j++
            val run = s.substring(i, j)
            val ends = Syllabary.segment(run)
            if (ends != null) {
                var from = 0
                for (e in ends) {
                    token(i + from, i + e)
                    from = e
                }
            } else {
                var k = 0
                while (k < run.length) {
                    var len = minOf(Syllabary.MAX_LEN, run.length - k)
                    while (len > 1 && !Syllabary.isSyllable(run.substring(k, k + len))) len--
                    token(i + k, i + k + len)
                    k += len
                }
            }
            i = j
        }
        map[n] = sb.length
        previewMap = map
        spacedSrc = s.toString()
        spacedMap = map
        spacedOut = sb.toString()
        return spacedOut
    }

    private fun strokeGlyph(c: Char): Char = when (c) {
        'h' -> '一'
        's' -> '丨'
        'p' -> '丿'
        'n' -> '丶'
        '*' -> '*'
        '\'' -> '·'   // 笔画组词的分字符
        else -> 'ㄥ'
    }

    /** 上屏文字,并记下时间(笔画不进输入框,光标位置的变化要靠这个时间来区分是谁挪的)。 */
    private fun commitTo(ic: InputConnection, text: String) {
        lastOwnEditAt = SystemClock.uptimeMillis()
        ic.commitText(text, 1)
        noteChars(text)
    }

    /** 上屏的文字里有汉字:记进「用过的不同汉字」(密码框等不记录学习的输入框不记)。在后台线程做,别在打字的线程里读文件。 */
    private fun noteChars(text: String) {
        if (!allowLearn) return
        var han = false
        for (ch in text) if (ch.code >= 0x2E80) { han = true; break }   // 纯字母 / 标点 / 空格不用起任务
        if (!han) return
        val app = applicationContext
        ioPool.execute { UserData.chars(app).note(text) }
    }

    // ------------------------------------------------------------ 中文联想

    /** 记一笔:这个词刚上屏。extend = 点的是联想词,联想前缀接着往后长。 */
    private fun noteChineseCommit(text: String, extend: Boolean) {
        if (text.isEmpty() || mode == Mode.ENGLISH) return
        val prev = prevChinese
        if (allowLearn && prev != null && prev.length <= 8 && text.length <= 8) {
            val ctx = applicationContext
            val prev2 = prevChinese2
            worker.execute {
                val c = UserData.chain(ctx)
                c.learn(prev, text)
                if (prev2 != null && prev2.length <= 8) c.learn(prev2 + UserChain.SEP + prev, text)
            }
        }
        val key = assocKey
        assocKey = if (extend && key != null && key.length + text.length <= 6) key + text else text
        prevChinese = text
    }

    /** 联想断开:打了标点/空格/回车/退格,或者换了输入框、挪了光标。 */
    private fun breakAssoc() {
        prevChinese = null
        assocKey = null
        if (mode != Mode.ENGLISH && composing.isEmpty()) {
            main.removeCallbacks(assocClear)
            clearCandidates()
        }
    }

    /**
     * 拼音/笔画:上屏一个词之后,在候选栏给出联想:我自己接过的词在前,词库里以它开头的词的后半截在后。
     * 词库没加载就先加载(加载完会再来一次)。查询放在词库线程,不堵住候选查询。
     */
    private fun showChineseAssoc(): Boolean {
        main.removeCallbacks(assocClear)
        val key = assocKey
        // 中文联想只在密码框关闭;网址/搜索框、声明"不要建议"的输入框(GPT、浏览器地址栏等)照样要联想。
        // 是否记录我的用词仍由 allowLearn 单独控制。
        if (key == null || secureField || composing.isNotEmpty() ||
            (mode != Mode.PINYIN && mode != Mode.STROKE)
        ) {
            return false
        }
        if (dictState[KIND_PINYIN] == 0) loadKind(KIND_PINYIN)
        val prev = prevChinese
        val prev2 = prevChinese2
        val learnOn = allowLearn
        val ctx = applicationContext
        val gen = ++queryGen
        loader.execute {
            val list = ArrayList<Candidate>()
            val seen = HashSet<String>()
            try {
                val chain: List<String> =
                    if (learnOn && prev != null) UserData.chain(ctx).next(prev2, prev) else emptyList()
                val eng = pinyinEngine as? PinyinEngine
                // 搭配模型预测的「下一个字」和词库补全(已按搭配分排过序)
                val preds: List<String> = eng?.predictNext(key, 6) ?: emptyList()
                // 搭配模型预测的「下一个词」(吃 → 苹果)
                val words: List<String> = eng?.predictWords(key, 4) ?: emptyList()
                val fol: List<String> = eng?.followers(key, 12) ?: emptyList()
                // 混排:我最近接过的前 2 个先放(只学过一两次的接词不会把更可能的挤掉),
                // 然后「预测字」「预测词」「词库补全」交替,最后是我剩下的接词
                for (i in 0 until minOf(2, chain.size)) if (seen.add(chain[i])) list.add(Candidate(chain[i], 0, 2))
                val n = maxOf(preds.size, words.size, fol.size)
                for (i in 0 until n) {
                    if (i < preds.size && seen.add(preds[i])) list.add(Candidate(preds[i], 0, 2))
                    if (i < words.size && seen.add(words[i])) list.add(Candidate(words[i], 0, 2))
                    if (i < fol.size && seen.add(fol[i])) list.add(Candidate(fol[i], 0, 2))
                }
                for (i in 2 until chain.size) if (seen.add(chain[i])) list.add(Candidate(chain[i], 0, 2))
            } catch (t: Throwable) {
                // 查不出来就不显示联想
            }
            val shown = if (list.size > 12) ArrayList(list.subList(0, 12)) else list
            main.post {
                if (gen == queryGen && composing.isEmpty() && assocKey == key) {
                    applyCandidates("", shown)
                    if (shown.isNotEmpty()) {
                        main.removeCallbacks(assocClear)
                        main.postDelayed(assocClear, 6000)
                    }
                }
            }
        }
        return true
    }

    /**
     * 上屏一个词之后的收尾。还有没上屏的拼音/笔画就接着查候选;组合区空了就查联想。
     * 联想结果回来之前不先把候选栏清空,回来后直接替换,这样不会出现 候选 → 工具栏 → 联想 的一闪。
     */
    private fun afterChineseCommit() {
        if (composing.isNotEmpty()) {
            requery()
            return
        }
        queryGen++
        onComposingChanged()
        val started = showChineseAssoc()
        // 没有联想可查,或词库还没加载好(要等一会儿):照旧先清空,免得旧候选摆在那里点不动
        if (!started || pinyinEngine == null) applyCandidates("", emptyList())
    }

    private fun showComposing() {
        // 正在打的拼音 / 笔画 / 英文字母都不放进目标输入框(光标处什么都不显示),只在候选栏上方的预览条里显示;
        // 选中候选或按空格后才一次性上屏
        return
    }

    /** 组合内容变了:更新预览条;「分词/笔画」「清除/回车」这类键的文字也随之切换。 */
    private fun onComposingChanged() {
        pushPreview()
        val c = composing.isNotEmpty()
        if (c != layoutComposing) {
            layoutComposing = c
            refreshLayout(animate = false)
        }
    }

    /** 查询放后台线程;用代数丢弃过期结果。 */
    private fun requery() {
        val code = composing.toString()
        val key = queryKey()
        val gen = ++queryGen
        // 旧候选已经不能点了(选词后剩下的拼音、退格…)就画淡一点,看得出在等;还能点的(只是接着多打了字母)保持原样
        candidateBar?.setStale(candidatesFor.isNotEmpty() && candidatesFor != key && !staleUsable(key))
        if (keepChunks) {
            keepChunks = false
        } else {
            // 输入变了:词块作废重切。但用户改过的块(变→编)要带到新的整句里,不然接着打字又变回去:先记下来,新整句出来时再合进去
            val old = chunkEdit
            if (mode == Mode.PINYIN && old != null && old.edited()) {
                val keep = ArrayList<ChunkEdit.Item>(old.size())
                for (i in 0 until old.size()) {
                    val it = old.get(i)
                    if (it.raw) break
                    keep.add(it)
                }
                carryItems = if (keep.isEmpty()) null else keep
            }
            resetChunks()
        }
        if (code.isEmpty()) {
            carryItems = null
            applyCandidates("", emptyList())
            return
        }
        val engine = currentEngine()
        if (engine == null) {
            applyCandidates(key, emptyList())
            return
        }
        onComposingChanged()
        // 拼音里「笔筛」打了笔画:只要第一个字笔顺对得上的词。笔画词库还没加载好时先给普通候选,加载完会自动再查一次
        val strokes = if (filterQueryOn()) filterStrokes.toString() else null
        val se = if (strokes != null) strokeEngine as? StrokeEngine else null
        // 笔画页里打了分字符:按词查(每个字一段笔画)。拼音词库没加载好时先只给第一个字的候选,加载完会自动再查一次
        val exact = exactActive()
        val wordMode = mode == Mode.STROKE && code.indexOf('\'') >= 0
        val zhMode = mode == Mode.PINYIN || mode == Mode.STROKE
        val tradReadyNow = tradReady
        val tradNow = tradOn
        val pe = if (wordMode) pinyinEngine as? PinyinEngine else null
        if (wordMode && pe == null) loadKind(KIND_PINYIN)
        // 用户改过的块(编)后面接着打字:尾巴的拼音要带着前面那个字的上下文查,才有「编译」这类联想(译)
        val tailJob = if (mode == Mode.PINYIN && !wordMode && !exact && strokes == null) makeTailJob(code) else null
        val hint = leanHintFor(code)   // 手指落点提示:查询线程里交给引擎(引擎自己核对输入串对得上才用)
        nearRun?.let { main.removeCallbacks(it) }   // 又有新输入:还没跑的「停下来后改正」作废
        val nearOk = nearKeyWanted && mode == Mode.PINYIN && !wordMode && !exact && strokes == null && tailJob == null &&
            engine is PinyinEngine && code.length >= engine.nearMin
        worker.execute {
            if (gen != queryGen) return@execute   // 排队期间已有更新的输入:这个旧查询不用算了(最新一次的任务一定会跑)
            val dg = diag   // 查询过程中开关被改也不会算出离谱的耗时
            val tq = if (dg) android.os.SystemClock.elapsedRealtime() else 0L
            // 尾巴(改过的块后面新打的字母)先单独查,再带着前一块查;最后查整串:整句切块要用最后一次整串解码留下的状态
            var tailInfo: TailInfo? = null
            if (tailJob != null && engine is PinyinEngine) {
                try {
                    engine.stale = { gen != queryGen }
                    val tc = engine.query(tailJob.tail)
                    val alts = ArrayList<Candidate>()
                    for (c in tc) if (c.kind == 0 && c.consumed in 1..tailJob.tail.length && alts.size < 14) alts.add(c)
                    var chunks: List<Pair<String, String>>? = null
                    val f = tc.firstOrNull()
                    if (f != null && f.kind == 0 && f.consumed >= tailJob.tail.length) {
                        val segs = engine.sentenceChunks(tailJob.tail, f.text)
                        if (segs != null) chunks = segs.map { Pair(it.text, it.code) }
                    }
                    val c2 = tailJob.lastCode + tailJob.tail
                    val words = ArrayList<String>()
                    for (c in engine.query(c2)) {
                        if (c.consumed >= c2.length && c.text.length > tailJob.lastText.length && c.text.startsWith(tailJob.lastText)) {
                            val w = c.text.substring(tailJob.lastText.length)
                            if (w !in words) words.add(w)
                        }
                    }
                    tailInfo = TailInfo(tailJob.keep, tailJob.tail, tailJob.prefixText, alts, chunks, words)
                } catch (t: Throwable) {
                    // 查不到就当没有,走整句切块
                }
            }
            val result = try {
                (engine as? PinyinEngine)?.stale = { gen != queryGen }   // 查询中途又有新按键,贵的几步就不做了
                (engine as? EnglishEngine)?.stale = { gen != queryGen }  // 英文前缀和纠错扫描也能被后来的按键打断
                (engine as? PinyinEngine)?.leanHint = hint
                (engine as? EnglishEngine)?.leanHint = hint
                val isStale: () -> Boolean = { gen != queryGen }   // 笔画查询的取消函数:按参数传,不存在引擎里(主线程同步查不会误用)
                val found: List<Candidate> = when {
                    wordMode && engine is StrokeEngine -> engine.queryWords(code, pe, exact, isStale)
                    exact && engine is StrokeEngine -> engine.queryExact(code, isStale)
                    // 反查索引第一次用时在这里(后台线程)建
                    se != null && strokes != null && engine is PinyinEngine -> engine.queryFiltered(code, se.firstStrokes(strokes))
                    engine is StrokeEngine -> engine.queryCancellable(code, isStale)
                    else -> engine.query(code)
                }
                ErrorHint.clear("query")
                // 简繁转换和字形检查的结果都有缓存:在这个后台线程先算一遍,主线程 applyCandidates 里再调就全是命中,
                // 不会在打字那一下去问 ICU / 系统字体(首次出现的字才会慢)
                if (zhMode && tradReadyNow) {
                    TradConv.convert(found, tradNow)
                    GlyphFilter.filter(found)
                }
                found
            } catch (t: Throwable) {
                ErrorHint.set("query", ErrorHint.of("查询出错", t))
                emptyList()
            }
            (engine as? PinyinEngine)?.clearStale()   // 这次查询做完了:过期函数不留在线程上,后面别的任务读到旧的会误以为被取消
            (engine as? EnglishEngine)?.clearStale()
            if (dg) {
                val dt = android.os.SystemClock.elapsedRealtime() - tq
                if (dt >= 40) AppLog.d("MyIme", "slow query len=${code.length} ${dt}ms")   // 单次查询超过 40ms 才记
            }
            main.post {
                if (gen == queryGen) {
                    pendingTail = tailInfo
                    applyCandidates(key, result)
                    if (nearOk) scheduleNear(gen, code, key)
                }
            }
        }
    }

    /** 输入停下来 NEAR_IDLE_MS 以后试一次相邻键整句改正;期间又有新输入(queryGen 变了)就作废。 */
    private fun scheduleNear(gen: Int, code: String, key: String) {
        lastNearKey = key
        val r = Runnable { runNear(gen, code, key) }
        nearRun = r
        main.postDelayed(r, NEAR_IDLE_MS)
    }

    private fun runNear(gen: Int, code: String, key: String) {
        if (gen != queryGen || mode != Mode.PINYIN || composing.toString() != code || lastNearKey != key) return
        val pe = pinyinEngine as? PinyinEngine ?: return
        worker.execute {
            if (gen != queryGen) return@execute
            val adopted = try {
                pe.stale = { gen != queryGen }
                pe.nearFix(code)
            } catch (t: Throwable) {
                false
            }
            pe.clearStale()
            if (diag) AppLog.d("MyIme", pe.nearStats())
            if (!adopted) return@execute
            // 只刷新左边的「是不是 xxx」提示,候选列表一个字都不动
            main.post {
                if (gen == queryGen && lastNearKey == key && composing.toString() == code) pushFixChip()
            }
        }
    }

    private fun applyCandidates(code: String, list0: List<Candidate>) {
        // 拼音:第一个候选(整句)切成词块放在第二行;用户改过词块,改完的整句排在候选最前
        var list = list0
        if (mode == Mode.PINYIN && composing.isNotEmpty() && code.isNotEmpty()) {
            buildChunks(list0)
            val ed = editedCandidate()
            val extras = tailExtra
            val tm = tailMode
            tailExtra = emptyList()
            tailMode = false
            if (ed != null) {
                val l2 = ArrayList<Candidate>(list0.size + 1 + extras.size)
                val seen = HashSet<String>()
                l2.add(ed)
                seen.add(ed.text)
                for (c in extras) if (seen.add(c.text)) l2.add(c)   // 改过的字后面接着打:这里只显示尾巴那个字 / 词,不占满一整行
                if (!tm) for (c in list0) if (seen.add(c.text)) l2.add(c)
                list = l2
            }
        } else {
            resetChunks()
        }
        var shown = withEmoji(list)
        // 拼音、笔画的候选统一成当前字形:繁体开着全显示繁体,关着全显示简体(打简体、繁体笔画都行)
        if ((mode == Mode.PINYIN || mode == Mode.STROKE) && tradReady) shown = TradConv.convert(shown, tradOn)
        // 系统字体里没有字形的生僻字(显示成 NO GLYPH 方框)不放进候选
        if (mode == Mode.PINYIN || mode == Mode.STROKE) shown = GlyphFilter.filter(shown)
        candidatesFor = code
        candidates = shown
        if (diag && shown.isNotEmpty() && code.isNotEmpty()) noteTop(code, shown[0].text)
        candidateBar?.setStale(false)
        pushToBar(shown)
        // 拼音打错了(qui)且能改成合法拼音(qiu):预览里打错的字母按第几处错用不同颜色画,候选行最左边给改正后的拼音(同色),点一下就换成它。
        // 改正写法来自引擎的拼错容错(只在整串怎么也解释不了、能改成词库里的词时才有),所以简拼、混拼不会误提示;只在候选刷新时取一次
        pushFixChip()
        candidateBar?.setHint(
            ErrorHint.get("query") ?: when (mode) {
                Mode.PINYIN -> ErrorHint.get("pinyin") ?: if (filterQueryOn()) {
                    ErrorHint.get("stroke") ?: if (strokeEngine == null && dictState[KIND_STROKE] == 2) "笔画词库不可用,筛选没生效" else null
                } else {
                    (pinyinEngine as? PinyinEngine)?.fuzzyStatus()   // 模糊音开着却没生效时说明原因
                }
                Mode.STROKE -> ErrorHint.get("stroke")
                Mode.ENGLISH -> ErrorHint.get("english")
                else -> null
            } ?: ErrorHint.get("learn") ?: ErrorHint.get("clip") ?: ErrorHint.get("emoji"),
        )
        onComposingChanged()
    }

    /**
     * 把候选交给候选栏。开了「显示读音」且是拼音 / 笔画时,先在查询线程(不占主线程)算好每个候选的读音,
     * 再和候选一起交给候选栏,所以读音和候选同时出现、同时消失;没开就和以前一样当场交给候选栏。
     */
    private fun pushToBar(shown: List<Candidate>) {
        val bar = candidateBar ?: return
        val texts = shown.map { it.show ?: it.text }
        val m = mode
        if (!readingOn || shown.isEmpty() || (m != Mode.PINYIN && m != Mode.STROKE)) {
            bar.setCandidates(texts)
            return
        }
        val raw = composing.toString()
        val pe = pinyinEngine as? PinyinEngine   // 只用已经加载好的拼音词库,笔画页不会为了读音去加载它
        val ctx = applicationContext
        worker.execute {
            ToneMap.ensure(ctx)
            val reads = ArrayList<String>(shown.size)
            for (c in shown) reads.add(readingFor(c, m, raw, pe))
            // 这期间候选又变了就丢掉这批
            main.post { if (shown === candidates) candidateBar?.setCandidates(texts, readings = reads) }
        }
    }

    /** 一个候选的读音(带声调)。表情、非汉字、太长的不显示。 */
    private fun readingFor(c: Candidate, m: Mode, raw: String, pe: PinyinEngine?): String {
        val text = c.text
        if (c.kind == 3 || c.show != null || text.isEmpty() || text.length > 16) return ""
        var han = false
        for (ch in text) if (ch.code in 0x4E00..0x9FFF) { han = true; break }
        if (!han) return ""
        val sources = ArrayList<List<String>>(3)
        if (m == Mode.PINYIN && c.kind != 2 && c.consumed > 0) {
            typedSyllables(raw, c.consumed, text.length)?.let { sources.add(it) }   // 打的拼音最可信(长 zhang → zhǎng)
        }
        if (pe != null && pe.indexReady) {
            val rs = try { pe.readings(text, 3) } catch (t: Throwable) { emptyList() }
            for (r in rs) sources.add(r.split(' '))
        }
        return try { ToneMap.annotate(text, sources, (pinyinEngine as? PinyinEngine)?.fuzzyMask ?: 0) } catch (t: Throwable) { "" }
    }

    /** 已输入的拼音前 consumed 个字符切成音节,正好 n 个才算(对得上这个候选的字数);切不开返回 null。 */
    private fun typedSyllables(raw: String, consumed: Int, n: Int): List<String>? {
        val part = raw.substring(0, minOf(consumed, raw.length))
        val out = ArrayList<String>(n)
        for (piece in part.split('\'')) {
            if (piece.isEmpty()) continue
            for (ch in piece) if (ch !in 'a'..'z') return null
            val p = Syllabary.normalize(piece)
            val ends = Syllabary.segment(p) ?: return null
            var s = 0
            for (e in ends) {
                out.add(p.substring(s, e))
                s = e
            }
            if (out.size > n) return null
        }
        return if (out.size == n) out else null
    }

    /**
     * 中文候选(拼音/笔画,含联想词)里,某个词有对应的表情,就把表情(kind=3)放在整个候选列表的**最后**(0.49.2 起)。
     * 以前是紧跟在对应的词后面,每多一个有表情的词,后面的候选就往后挤一两格,所以多打一个字母,第 2、3 个候选的位置就会变;
     * 现在真候选的位置不受表情影响。表情格显示「词→表情」(用 Candidate.show),所以看得出是哪个词的表情;点了只上屏表情。
     * 表情不会排在第一位,空格/标点自动上屏的仍是原来的第一候选;
     * 按候选从前到后找,最多放 4 个(每个词最多 2 个,同一个表情不重复),免得候选栏被表情占满。
     */
    private fun withEmoji(list: List<Candidate>): List<Candidate> {
        if (list.isEmpty() || (mode != Mode.PINYIN && mode != Mode.STROKE)) return list
        val map = EmojiWords.map ?: return list
        var extra: ArrayList<Candidate>? = null
        val seenE = HashSet<String>()
        for (c in list) {
            if (extra != null && extra.size >= 4) break
            if (c.kind == 3) continue
            val es = map[c.text] ?: continue
            for (e in es) {
                if (extra != null && extra.size >= 4) break
                if (!seenE.add(e)) continue
                if (extra == null) extra = ArrayList(4)
                extra.add(Candidate(e, c.consumed, 3, c.text + "→" + e))   // 显示「好→👍」,点了只上屏表情(上屏用 text,不用 show)
            }
        }
        if (extra == null) return list
        val out = ArrayList<Candidate>(list.size + extra.size)
        out.addAll(list)
        out.addAll(extra)
        return out
    }

    private fun clearCandidates() {
        resetFilter()
        queryGen++
        // 本来就是空的(英文没装词库时每个键都会走到这里)就不用刷新界面
        if (candidates.isEmpty() && candidatesFor.isEmpty() && !layoutComposing && composing.isEmpty()) return
        applyCandidates("", emptyList())
    }

    private fun bestCandidate(): Candidate? {
        if (composing.isEmpty()) return null
        val code = composing.toString()
        if (chunkSel >= 0) return editedCandidate() ?: queryNow(code)?.firstOrNull()   // 正在选备选时按空格 / 标点:按当前(改过的)整句上屏
        if (candidatesFor == queryKey()) return candidates.firstOrNull()
        return queryNow(code)?.firstOrNull() // 候选还没回来,同步查一次
    }

    /** 同步查一次(候选还没回来时用);笔筛有笔画时也按笔画筛。 */
    private fun queryNow(code: String): List<Candidate>? {
        val e = currentEngine() ?: return null
        if (mode == Mode.STROKE && e is StrokeEngine && code.indexOf('\'') >= 0) {
            return e.queryWords(code, pinyinEngine as? PinyinEngine, exactActive())
        }
        if (mode == Mode.STROKE && e is StrokeEngine && exactActive()) return e.queryExact(code)
        if (filterQueryOn() && e is PinyinEngine) {
            val se = strokeEngine as? StrokeEngine
            if (se != null) return e.queryFiltered(code, se.firstStrokes(filterStrokes.toString()))
        }
        return e.query(code)
    }

    // ------------------------------------------------------------ 词块(候选栏上方的第二行)

    /** 当前整句切成的词块;null = 没有(不是拼音输入 / 还没有候选)。用户改过(换词、拆、并)后 edited() 为 true。 */
    @Volatile private var chunkEdit: ChunkEdit? = null
    private val CHUNK_CODE_MAX = 24   // 一块拼音最多这么多字母(在块里打字时的上限)
    private var chunkSel = -1   // 点中的那一块;-1 = 没有。有的话候选栏显示这一块的备选
    private var keepChunks = false   // 下一次 requery 不要丢掉词块(换完词、退出备选时用)

    /** 点中一块以后查好的「拆成单字 / 并下一块」。 */
    private class ChunkPlan(val splitTexts: List<String>?, val splitCodes: List<String>?, val mergeText: String?)
    private var chunkPlan: ChunkPlan? = null
    private var chunkAltOrig: List<String> = emptyList()   // 备选里每一项的原始(简体)文字,和 candidates 一一对应;拆 / 并这类操作项是空串

    private fun resetChunks() {
        if (chunkEdit == null && chunkSel < 0) return
        chunkEdit = null
        chunkSel = -1
        chunkPlan = null
        chunkAltOrig = emptyList()
        candidateBar?.setChunks(emptyList(), emptyList(), -1)
        pushPreview()   // 预览里不再高亮
    }

    /** 词块 / 备选里的文字也跟着简繁设置走。 */
    private fun dispChunk(t: String): String =
        if (tradReady) TradConv.convert(listOf(Candidate(t, 0)), tradOn).firstOrNull()?.text ?: t else t

    private fun pushChunks() {
        val ce = chunkEdit
        if (ce == null) {
            candidateBar?.setChunks(emptyList(), emptyList(), -1)
            return
        }
        val texts = ArrayList<String>(ce.size())
        val raws = ArrayList<Boolean>(ce.size())
        for (i in 0 until ce.size()) {
            val it = ce.get(i)
            texts.add(if (it.raw) it.text else dispChunk(it.text))
            raws.add(it.raw)
        }
        var reads: List<String> = emptyList()
        if (BarRows.chunk) {
            // 每块的读音(带声调,按字对应):预览条里自动补字母要用,词块行上方显不显示由 BarRows.read 管。已经算过的直接用;没算过的交给后台线程,算好再刷新一次
            val rl = ArrayList<String>(ce.size())
            var missing = false
            for (i in 0 until ce.size()) {
                val it = ce.get(i)
                if (it.raw) { rl.add(""); continue }
                val v = chunkReadCache[it.text + "\u0001" + it.code]
                if (v == null) missing = true
                rl.add(v ?: "")
            }
            if (BarRows.read) reads = rl
            if (missing) fillChunkReads(ce)
        }
        candidateBar?.setChunks(texts, raws, chunkSel, reads)
        pushPreview()   // 点中的块变了:预览里高亮的拼音跟着变
    }

    private val chunkReadCache = HashMap<String, String>()   // 只在主线程读写:「文字\u0001拼音」→ 带声调的读音(空串 = 没有)

    /** 后台把还没有读音的词块算出来(声调表、词库读音都在后台读),算好回主线程刷新词块行。 */
    private fun fillChunkReads(ce: ChunkEdit) {
        val todo = ArrayList<Array<String>>()
        for (i in 0 until ce.size()) {
            val it = ce.get(i)
            if (!it.raw && !chunkReadCache.containsKey(it.text + "\u0001" + it.code)) todo.add(arrayOf(it.text, it.code))
        }
        if (todo.isEmpty()) return
        val pe = pinyinEngine as? PinyinEngine
        val ctx = applicationContext
        worker.execute {
            if (chunkEdit !== ce) return@execute   // 排队期间这套词块已经换掉了,这批不用算
            ToneMap.ensure(ctx)
            val done = ArrayList<Array<String>>(todo.size)
            for (t in todo) done.add(arrayOf(t[0], t[1], chunkReading(t[0], t[1], pe)))
            main.post {
                if (chunkReadCache.size > 400) chunkReadCache.clear()
                for (d in done) chunkReadCache[d[0] + "\u0001" + d[1]] = d[2]
                if (chunkEdit === ce && BarRows.chunk) pushChunks()
            }
        }
    }

    /**
     * 一个词块的读音(带声调)。来源按可信度:① 这一块打的拼音(开着模糊音时,打 zi 也认得「知」是 zhī);② 词库里这个词的读音;
     * ③ 声调表里每个字最常用的读音。个数对不上字数的(表情、符号)返回空串。
     */
    private fun chunkReading(text: String, code: String, pe: PinyinEngine?): String {
        if (text.isEmpty() || text.length > 16) return ""
        var han = false
        for (ch in text) if (ch.code in 0x4E00..0x9FFF) { han = true; break }
        if (!han) return ""
        val sources = ArrayList<List<String>>(3)
        ChunkEdit.syllables(code)?.let { if (it.size == text.length) sources.add(it) }
        if (pe != null && pe.indexReady) {
            val rs = try { pe.readings(text, 3) } catch (t: Throwable) { emptyList() }
            for (r in rs) sources.add(r.split(' '))
        }
        return try { ToneMap.annotate(text, sources, pe?.fuzzyMask ?: 0) } catch (t: Throwable) { "" }
    }

    /** 一个新的候选结果到了:把第一个候选(整句)切成词块。用户已经改过的不重切。 */
    private var carryItems: List<ChunkEdit.Item>? = null   // 输入变化前用户改过的块(开头连续的非拼音块),等新整句出来合进去

    /**
     * 改过的块后面的尾巴:keep = 保留前几个旧块;alts = 尾巴单独查出来的备选;chunks = 尾巴自己切的词块;
     * ctxWords = 前一块的文字 + 尾巴的拼音 能组成的词(去掉前一块文字后剩下的部分,编 + yi → 译),排好序。
     */
    private class TailInfo(
        val keep: Int, val tail: String, val prefixText: String,
        val alts: List<Candidate>, val chunks: List<Pair<String, String>>?, val ctxWords: List<String>,
    )
    private class TailJob(val keep: Int, val lastText: String, val lastCode: String, val tail: String, val prefixText: String)

    @Volatile private var pendingTail: TailInfo? = null
    private var tailExtra: List<Candidate> = emptyList()   // 尾巴的接续和备选(只显示尾巴那个字 / 词),排在改过的整句后面
    private var tailMode = false                            // 这一批候选是「改过的整句 + 尾巴备选」,不再列别的整句

    /** 有改过的旧块、旧块的拼音还是新输入的开头、后面又多了字母(尾巴):给出查尾巴要用的信息;其他情况 null。 */
    private fun makeTailJob(code: String): TailJob? {
        val carry = carryItems ?: return null
        val letters = code.replace("'", "")
        var off = 0
        var keep = 0
        for (k in carry.indices) {
            val c = carry[k].code
            if (c.isEmpty() || !letters.startsWith(c, off)) break
            off += c.length
            keep = k + 1
        }
        if (keep == 0 || off >= letters.length) return null
        val last = carry[keep - 1]
        val sb = StringBuilder()
        for (k in 0 until keep) sb.append(carry[k].text)
        return TailJob(keep, last.text, last.code, letters.substring(off), sb.toString())
    }

    private fun buildChunks(list: List<Candidate>) {
        val carry = carryItems
        carryItems = null
        val tailInfo = pendingTail
        pendingTail = null
        tailExtra = emptyList()
        tailMode = false
        if (mode != Mode.PINYIN || composing.isEmpty()) {
            resetChunks()
            return
        }
        if (chunkEdit?.edited() == true) {
            pushChunks()
            return
        }
        val first = list.firstOrNull()
        val pe = pinyinEngine as? PinyinEngine
        if (first == null || first.kind != 0 || pe == null || first.consumed <= 0) {
            resetChunks()
            return
        }
        val raw = composing.toString()
        val letters = raw.replace("'", "")
        val items = ArrayList<ChunkEdit.Item>()
        var covered = 0
        val segs = pe.sentenceChunks(raw, first.text)
        if (segs != null) {
            for (c in segs) {
                items.add(ChunkEdit.Item(c.text, c.code, false))
                covered += c.code.length
            }
        } else {
            val code = raw.substring(0, first.consumed.coerceAtMost(raw.length)).replace("'", "")
            if (code.isEmpty()) {
                resetChunks()
                return
            }
            items.add(ChunkEdit.Item(first.text, code, false))
            covered = code.length
        }
        if (covered > letters.length) {
            resetChunks()
            return
        }
        if (covered < letters.length) {
            val tail = letters.substring(covered)
            items.add(ChunkEdit.Item(tail, tail, true))
        }
        // 接着打字 / 退格以后,用户改过的块保留:找最靠后的一个「新旧都是块边界、前面的拼音也一样」的位置,
        // 这之前用旧块(改过的),这之后用新切出来的
        var outItems: List<ChunkEdit.Item> = items
        var carried = false
        if (carry != null && tailInfo != null && tailInfo.keep in 1..carry.size) {
            // 改过的块后面接着打字:前面保留改过的块;尾巴带着前一个字的上下文(编 + yi → 译),没有接续就用尾巴自己切的块
            val merged = ArrayList<ChunkEdit.Item>(tailInfo.keep + 4)
            var prefixLetters = 0
            for (k in 0 until tailInfo.keep) {
                merged.add(carry[k])
                prefixLetters += carry[k].code.length
            }
            var tailText = ""
            val ch = tailInfo.chunks
            if (tailInfo.ctxWords.isNotEmpty()) {
                tailText = tailInfo.ctxWords[0]
                merged.add(ChunkEdit.Item(tailText, tailInfo.tail, false))
            } else if (ch != null && ch.sumOf { it.second.length } == tailInfo.tail.length) {
                for (c in ch) {
                    merged.add(ChunkEdit.Item(c.first, c.second, false))
                    tailText += c.first
                }
            } else {
                merged.add(ChunkEdit.Item(tailInfo.tail, tailInfo.tail, true))
            }
            outItems = merged
            carried = true
            // 尾巴的接续和备选:上屏的是「改过的前面 + 这个字 / 词」,候选栏上只显示这个字 / 词
            val ex = ArrayList<Candidate>()
            val seenT = HashSet<String>()
            seenT.add(tailText)
            val all = consumedForLetters(letters.length)
            for (w in tailInfo.ctxWords.drop(1).take(5)) if (seenT.add(w)) ex.add(Candidate(tailInfo.prefixText + w, all, 0, w))
            for (a in tailInfo.alts) {
                if (!seenT.add(a.text)) continue
                ex.add(Candidate(tailInfo.prefixText + a.text, consumedForLetters(prefixLetters + a.consumed), 0, a.text))
            }
            tailExtra = ex
            tailMode = true
        } else if (carry != null) {
            val newStart = HashMap<Int, Int>()   // 累计字母数 → 从第几块开始是这个位置之后的新块
            newStart[0] = 0
            var acc = 0
            for (idx in items.indices) {
                if (items[idx].raw) break
                acc += items[idx].code.length
                newStart[acc] = idx + 1
            }
            var best = -1
            var bestOff = 0
            var off = 0
            val joined = StringBuilder()
            for (k in carry.indices) {
                off += carry[k].code.length
                joined.append(carry[k].code)
                if (!letters.startsWith(joined.toString())) break
                if (newStart.containsKey(off)) {
                    best = k
                    bestOff = off
                }
            }
            if (best >= 0) {
                val merged = ArrayList<ChunkEdit.Item>(items.size)
                for (k in 0..best) merged.add(carry[k])
                for (idx in (newStart[bestOff] ?: 0) until items.size) merged.add(items[idx])
                var same = merged.size == items.size
                if (same) {
                    for (q in merged.indices) {
                        if (merged[q].text != items[q].text || merged[q].code != items[q].code || merged[q].raw != items[q].raw) {
                            same = false
                            break
                        }
                    }
                }
                if (!same) {
                    outItems = merged
                    carried = true
                }
            }
        }
        val built = ChunkEdit(outItems)
        if (carried) built.markEdited()
        chunkEdit = built
        chunkSel = -1
        pushChunks()
    }

    /** 拼音字母数 → 在输入串里吃掉的字符数(含中间的分词符)。 */
    private fun consumedForLetters(letters: Int): Int {
        var n = 0
        for (i in composing.indices) {
            if (composing[i] == '\'') continue
            if (++n == letters) {
                var j = i + 1
                while (j < composing.length && composing[j] == '\'') j++
                return j
            }
        }
        return composing.length
    }

    /** 用户改过词块以后,改完的整句(只含开头连续的非拼音块;后面的拼音留在输入里)。没改过返回 null。 */
    private fun editedCandidate(): Candidate? {
        val ce = chunkEdit ?: return null
        if (!ce.edited()) return null
        val t = ce.text()
        if (t.isEmpty()) return null
        return Candidate(t, consumedForLetters(ce.letters()))
    }

    /** 当前输入有可提示的改正写法就返回它:引擎记的「输入 → 改正」必须正好对得上现在的输入(过期的不用)。 */
    private fun hintFixNow(): String? {
        if (mode != Mode.PINYIN || composing.isEmpty() || ErrorHint.get("query") != null || filterQueryOn()) return null
        val f = (pinyinEngine as? PinyinEngine)?.typoFix ?: return null
        return if (f.first == composing.toString() && f.second != f.first) f.second else null
    }

    /** 点了预览行右边的「是不是 xxx」:把输入串换成改正后的拼音,重新查词。点的时候现算,不用存旧结果。 */
    private fun applyHintFix() {
        if (mode != Mode.PINYIN || composing.isEmpty()) return
        val fix = hintFixNow() ?: return
        candidateBar?.setFixChip(null, NO_INTS)   // 点了就消失,不等新候选出来
        // 按错的反馈(40):只差一个字母、而且是相邻键(i 按成 u),说明那一下手指落偏了
        val old = composing.toString()
        if (old.length == fix.length) {
            var at = -1
            var diffs = 0
            for (i in old.indices) if (old[i] != fix[i]) { diffs++; at = i }
            if (diffs == 1 && Typo.neighbors(old[at].lowercaseChar()).indexOf(fix[at].lowercaseChar()) >= 0) {
                keyboardView?.noteTouchError(old[at], fix[at])
            }
        }
        composing.setLength(0)
        composing.append(fix)
        showComposing()
        requery()
    }

    private fun onChunkTap(i: Int) {
        val ce = chunkEdit ?: return
        if (mode != Mode.PINYIN || composing.isEmpty() || i !in 0 until ce.size() || ce.get(i).raw) return
        if (chunkSel == i) {
            exitChunk()
            return
        }
        if (pinyinEngine !is PinyinEngine) return
        chunkSel = i
        val gen = ++queryGen   // 之前排队的整句查询结果不要再盖掉备选
        pushChunks()
        loadChunkAlts(i, gen, resolveText = false)
    }

    /**
     * 在后台查第 i 块的备选(这一块的拼音单独查整个词库、拆成单字、并下一块),查好回到主线程显示。
     * resolveText = true:这一块的拼音是用户刚改过的,文字还是临时的(拼音字母),查到词就把文字换成排第一的词。
     */
    private fun loadChunkAlts(i: Int, gen: Int, resolveText: Boolean) {
        val ce = chunkEdit ?: return
        val pe = pinyinEngine as? PinyinEngine ?: return
        if (i !in 0 until ce.size()) return
        val cur = ce.get(i)
        val next = if (i + 1 < ce.size()) ce.get(i + 1) else null
        worker.execute {
            val alts = try { pe.wordsFor(cur.code, 40) } catch (t: Throwable) { emptyList() }
            var splitT: List<String>? = null
            var splitC: List<String>? = null
            try {
                val syl = ChunkEdit.syllables(cur.code)
                if (syl != null && syl.size >= 2 && syl.joinToString("") == cur.code) {
                    val ts = ArrayList<String>(syl.size)
                    for (sy in syl) {
                        val w = pe.wordsFor(sy, 1).firstOrNull()
                        if (w == null) { ts.clear(); break }
                        ts.add(w)
                    }
                    if (ts.size == syl.size) { splitT = ts; splitC = syl }
                }
            } catch (t: Throwable) {
                // 拆不开就不给「拆成单字」
            }
            val merge = try { if (next != null) pe.wordsFor(cur.code + next.code, 1).firstOrNull() else null } catch (t: Throwable) { null }
            main.post {
                val now = chunkEdit
                if (gen != queryGen || chunkSel != i || now == null || i >= now.size()) return@post
                if (resolveText) {
                    // 拼音在这期间又被改了:这一份结果作废,等最新那次
                    if (now.get(i).code != cur.code) return@post
                    // 整个词库里这一段拼音排第一的词;没有就用每个音节各自排第一的字拼起来;还是没有(没打完)就留拼音字母
                    val best = alts.firstOrNull() ?: splitT?.joinToString("")
                    if (best != null && best.isNotEmpty() && best != now.get(i).text) {
                        now.recode(i, best, cur.code)
                        pushChunks()
                    }
                }
                showChunkAlts(now.get(i), alts, ChunkPlan(splitT, splitC, merge))
            }
        }
    }

    // ---- 点中一块以后,打字 / 退格直接改这一块的拼音

    /** 输入串里第 n 个拼音字母(不算分词符)之后的位置;n ≤ 0 是 0,字母不够就是串尾。 */
    private fun indexAfterLetters(n: Int): Int {
        if (n <= 0) return 0
        var k = 0
        for (i in composing.indices) {
            if (composing[i] == '\'') continue
            if (++k == n) return i + 1
        }
        return composing.length
    }

    /** 点中的那一块的拼音在输入串里的范围 [开始, 结束);没点中 / 对不上返回 null。 */
    private fun chunkRange(): IntArray? {
        val ce = chunkEdit ?: return null
        val sel = chunkSel
        if (sel < 0 || sel >= ce.size() || ce.get(sel).raw) return null
        var before = 0
        for (i in 0 until sel) before += ce.get(i).code.length
        val len = ce.get(sel).code.length
        var s = indexAfterLetters(before)
        while (s < composing.length && composing[s] == '\'') s++   // 块与块之间的分词符不算这一块的
        val e = indexAfterLetters(before + len)
        return if (e > s && e <= composing.length) intArrayOf(s, e) else null
    }

    /**
     * 点中了一个词块时,键盘打的字母 / 退格只改这一块的拼音:字母接在这一块拼音后面,退格删这一块拼音的最后一个字母;
     * 别的块、别的块里换过的词都不动。改完这一块的文字换成新拼音排第一的词,候选行换成新拼音的备选。
     * add = null 表示退格。返回 true = 已经处理(调用方不用再走普通输入);false = 对不上,走普通输入。
     */
    private fun editChunkCode(add: Char?): Boolean {
        val ce = chunkEdit ?: return false
        val sel = chunkSel
        if (mode != Mode.PINYIN || sel < 0 || sel >= ce.size()) return false
        val range = chunkRange() ?: return false
        val cur = ce.get(sel)
        if (add != null && cur.code.length >= CHUNK_CODE_MAX) return true   // 一块拼音太长了:不再接,也不要把选中状态弄丢
        lastOwnEditAt = SystemClock.uptimeMillis()
        if (add == null) {
            composing.deleteCharAt(range[1] - 1)
            if (cur.code.length == 1) {
                // 这一块的拼音删光了:整块去掉,回到整句候选(别的块的改动保留)
                ce.remove(sel)
                chunkSel = -1
                chunkPlan = null
                chunkAltOrig = emptyList()
                if (composing.isEmpty() && pickStack.isNotEmpty()) undoLastPick()
                if (composing.isNotEmpty() && ce.size() > 0 && !ce.get(0).raw) keepChunks = true else resetChunks()
                showComposing()
                requery()
                return true
            }
        } else {
            composing.insert(range[1], add)
        }
        val newCode = Syllabary.normalize(if (add == null) cur.code.substring(0, cur.code.length - 1) else cur.code + add)
        // 先用拼音字母顶着:查到词再换。这样快速连打时,输入串和词块的拼音始终一一对得上
        ce.recode(sel, newCode, newCode)
        val gen = ++queryGen
        candidates = emptyList()   // 旧备选对应旧拼音,不能再点
        chunkAltOrig = emptyList()
        candidateBar?.setStale(true)
        pushChunks()
        onComposingChanged()
        loadChunkAlts(sel, gen, resolveText = true)
        return true
    }

    /** 候选栏换成点中那一块的备选:原词在最前(点它 = 不改),然后是「拆成单字 / 并下一块」,再是这一段拼音的所有词。 */
    private fun showChunkAlts(cur: ChunkEdit.Item, alts: List<String>, plan: ChunkPlan) {
        val list = ArrayList<Candidate>()
        val orig = ArrayList<String>()
        val seen = HashSet<String>()
        if (!cur.raw) {
            val d = dispChunk(cur.text)
            seen.add(d)
            list.add(Candidate(d, 0))
            orig.add(cur.text)
        }
        if (plan.splitTexts != null) {
            list.add(Candidate("拆成单字", 0, 4))
            orig.add("")
        }
        if (plan.mergeText != null) {
            list.add(Candidate("并下一块", 0, 5))
            orig.add("")
        }
        for (w in alts) {
            val d = dispChunk(w)
            if (!seen.add(d)) continue
            list.add(Candidate(d, 0))
            orig.add(w)
        }
        chunkPlan = plan
        chunkAltOrig = orig
        candidates = list
        candidatesFor = "\u0001chunk"   // 和 queryKey() 永远不同:别处把它当过期候选,不会按它的 consumed 去上屏
        candidateBar?.setStale(false)
        candidateBar?.setCandidates(list.map { it.text })
    }

    private fun onChunkPicked(index: Int) {
        val ce = chunkEdit ?: return
        val sel = chunkSel
        val c = candidates.getOrNull(index) ?: return
        val plan = chunkPlan
        var changed = false
        var learnCode: String? = null
        var learnText: String? = null
        when (c.kind) {
            4 -> if (plan?.splitTexts != null && plan.splitCodes != null) changed = ce.split(sel, plan.splitTexts, plan.splitCodes)
            5 -> if (plan?.mergeText != null) {
                val code = ce.get(sel).code + ce.get(sel + 1).code
                if (ce.merge(sel, plan.mergeText)) {
                    changed = true
                    learnCode = code
                    learnText = plan.mergeText
                }
            }
            else -> {
                val o = chunkAltOrig.getOrNull(index)
                if (o != null && o.isNotEmpty()) {
                    val code = ce.get(sel).code
                    if (ce.replace(sel, o)) {
                        changed = true
                        learnCode = code
                        learnText = o
                    }
                }
            }
        }
        // 选了哪个词就记哪个:这一段拼音下次这个词排在前面(整句也跟着靠前)
        if (changed && allowLearn && learnCode != null && learnText != null) {
            currentEngine()?.learn(learnCode, learnText)
        }
        exitChunk()
    }

    /** 回到整句候选(词块保留,改过的整句排在最前)。 */
    private fun exitChunk() {
        chunkSel = -1
        chunkPlan = null
        chunkAltOrig = emptyList()
        keepChunks = true
        pushChunks()
        requery()
    }

    /** 拼音:选了一个词,先攒着不上屏。必须在从 composing 里删掉它的拼音之前调用。 */
    private fun holdPick(c: Candidate) {
        val n = c.consumed.coerceIn(1, composing.length)
        pickStack.add(arrayOf(c.text, composing.substring(0, n)))
        pending.append(c.text)
    }

    /** 把攒着的词一次性上屏。 */
    private fun flushPending(ic: InputConnection) {
        if (pending.isNotEmpty()) commitTo(ic, pending.toString())
        pending.clear()
        pickStack.clear()
    }

    /** 放弃攒着的词(不上屏):光标被挪走、关闭候选、换输入框。 */
    private fun dropPending() {
        pending.clear()
        pickStack.clear()
    }

    /** 退格退掉了剩下的最后一个拼音字母:把最后选的那个词还原成拼音,接着编辑。 */
    private fun undoLastPick() {
        val top = pickStack.removeAt(pickStack.size - 1)
        pending.setLength(maxOf(0, pending.length - top[0].length))
        composing.insert(0, top[1])
        wordCodes.clear()
        wordTexts.clear()
        wordTail = null
        prevChinese = null
        assocKey = null
    }

    /**
     * 候选还是上一次输入的结果,但新输入只是在后面接着多打了字母(旧输入是新输入的开头):
     * 旧候选吃掉的那几个字母仍然在最前面,点它就按那几个字母上屏,剩下的接着打。
     * 这样打得快、候选还没刷新时点候选不会被当成过期点击丢掉。退格、选词后剩下的拼音、改了笔筛这类情况不算(旧候选对不上了)。
     */
    private fun staleUsable(key: String): Boolean {
        if (mode != Mode.PINYIN && mode != Mode.STROKE) return false
        val old = candidatesFor
        if (old.isEmpty() || chunkSel >= 0 || filterQueryOn() || exactActive()) return false
        if (old.indexOf('\u0001') >= 0 || old.indexOf('\u0002') >= 0) return false
        return key.length > old.length && key.startsWith(old)
    }

    private fun onCandidatePicked(index: Int) {
        val ic = currentInputConnection ?: return
        if (chunkSel >= 0) {   // 候选栏里现在是某一块的备选
            onChunkPicked(index)
            return
        }
        if (candidatesFor != queryKey() && !staleUsable(queryKey())) return // 过期的点击
        val c = candidates.getOrNull(index) ?: return
        if (diag && c.kind != 3) notePick(index)   // 46:调试日志开着时统计选的是第几个(表情不算)
        if (mode == Mode.ENGLISH) {
            pickEnglish(ic, c)
            return
        }
        if (c.kind == 3) {   // 点了表情:直接上屏。不记进用词习惯,也不拿它做联想
            ic.beginBatchEdit()
            if (mode == Mode.PINYIN && composing.isNotEmpty()) holdPick(c) else commitTo(ic, c.text)
            if (composing.isNotEmpty()) {
                composing.delete(0, c.consumed.coerceIn(1, composing.length))
                resetFilter()
                if (composing.isEmpty()) flushPending(ic)
                if (composing.isNotEmpty()) showComposing()
            }
            ic.endBatchEdit()
            if (composing.isNotEmpty()) {
                prevChinese = null
                assocKey = null
                requery()
            } else {
                breakAssoc()
            }
            return
        }
        if (composing.isEmpty()) {
            if (c.kind == 2) {   // 点了联想词:上屏,联想前缀接着往后长
                ic.beginBatchEdit()
                commitTo(ic, c.text)
                noteChineseCommit(c.text, true)
                ic.endBatchEdit()
                showChineseAssoc()
            }
            return
        }
        learnChinese(c)
        ic.beginBatchEdit()
        if (mode == Mode.PINYIN) holdPick(c) else commitTo(ic, c.text)
        noteChineseCommit(c.text, false)
        composing.delete(0, c.consumed.coerceIn(1, composing.length))
        if (composing.isEmpty()) flushPending(ic)
        afterPick()
        if (composing.isNotEmpty()) showComposing()
        ic.endBatchEdit()
        afterChineseCommit()
        afterCommit()
    }

    /**
     * 长按中文候选(拼音 / 笔画,含联想词):查这个字 / 词的读音(拼音词库)和笔画数、笔顺(笔画词库),弹在候选栏上方。
     * 查询放后台线程;没加载的词库这时才去加载(平时不用就不占内存、不耗电),加载好之前提示再长按一次。
     * 词库里的读音不带声调,这里用声调表补上(nǐ hǎo),多音字列出几个。
     */
    private fun requestInfo(index: Int): Boolean {
        if (mode != Mode.PINYIN && mode != Mode.STROKE) return false
        if (candidatesFor != queryKey()) return false
        val c = candidates.getOrNull(index) ?: return false
        if (c.kind == 3 || c.text.isEmpty()) return false
        val text = c.show ?: c.text
        val pe = pinyinEngine as? PinyinEngine
        val se = strokeEngine as? StrokeEngine
        if (pe == null) loadKind(KIND_PINYIN)
        if (se == null) loadKind(KIND_STROKE)
        val gen = queryGen
        worker.execute {
            val readings = try { pe?.readings(text) } catch (t: Throwable) { null }
            ToneMap.ensure(applicationContext)
            val toned = try { ToneMap.tonedList(text, readings) } catch (t: Throwable) { emptyList() }
            val info = try { se?.infoOf(text) } catch (t: Throwable) { null }
            val parts = ArrayList<String>()
            parts.add(text)
            if (toned.isNotEmpty()) parts.add(toned.joinToString(" / ")) else if (pe == null) parts.add("读音加载中,稍后再长按")
            if (se == null) {
                parts.add("笔画加载中,稍后再长按")
            } else if (info != null) {
                parts.add("${info.count} 画")
                val order = info.order
                if (order != null) parts.add(order)
            }
            if (parts.size == 1) parts.add("词库里没有这个字的读音和笔画")
            val msg = parts.joinToString("  ·  ")
            main.post { if (gen == queryGen && candidatesFor == queryKey()) candidateBar?.showInfo(index, msg) }
        }
        return true
    }

    /**
     * 候选栏右边的关闭键:收起候选区。
     * 正在打的拼音/笔画/英文词都直接放弃(不会上屏到输入框,也不记进用词习惯);联想词就是收起并断开联想。
     */
    private fun closeCandidates() {
        if (chunkSel >= 0) {   // 正在选某一块的备选:关闭键只是退回整句候选
            exitChunk()
            return
        }
        val ic = currentInputConnection
        main.removeCallbacks(assocClear)
        if (composing.isNotEmpty() && ic != null) {
            ic.beginBatchEdit()
            if (mode == Mode.ENGLISH) {
                // 放弃正在打的英文词:不上屏、不学习。其余收尾(清候选、查询代数)和上屏时一样
                composing.clear()
                autoFix = null
                candidates = emptyList()
                candidatesFor = ""
                queryGen++
            } else {
                ic.finishComposingText()
                composing.clear()
                dropPending()
            }
            ic.endBatchEdit()
        }
        prevChinese = null
        assocKey = null
        prevWord = null
        clearCandidates()
        afterCommit()
    }

    /** 标点等输入前:把已有的拼音/笔画按最佳候选上屏。 */
    private fun flushComposition(ic: InputConnection) {
        if (mode == Mode.ENGLISH) {
            if (composing.isNotEmpty()) commitEnglishWord(ic, auto = true, trailing = "")
            clearCandidates()
            return
        }
        var guard = 0
        while (composing.isNotEmpty() && guard++ < 64) {
            val c = bestCandidate()
            if (c == null) {
                if (mode == Mode.PINYIN) pending.append(composing) else commitTo(ic, "")
                composing.clear()
                break
            }
            if (mode == Mode.PINYIN) pending.append(c.text) else commitTo(ic, c.text)
            composing.delete(0, c.consumed.coerceIn(1, composing.length))
        }
        composing.clear()
        flushPending(ic)
        clearCandidates()
    }

    /** 切换模式/回车前:拼音字母原样上屏,笔画直接丢弃。 */
    private fun flushRaw(ic: InputConnection) {
        if (composing.isNotEmpty()) {
            if (mode == Mode.ENGLISH) {
                commitEnglishWord(ic, auto = false, trailing = "")
            } else {
                if (mode == Mode.PINYIN) pending.append(composing) else commitTo(ic, "")
                composing.clear()
                flushPending(ic)
            }
        }
        if (mode == Mode.ENGLISH) {
            prevWord = null
            main.removeCallbacks(assocClear)
        }
        prevChinese = null
        assocKey = null
        clearCandidates()
    }

    // ------------------------------------------------------------ 英文输入(补全 / 联想 / 纠错)与词频学习

    private fun englishActive(): Boolean = mode == Mode.ENGLISH && englishAssist && englishEngine != null

    /**
     * 把正在输入的英文词上屏。第一个候选是"原样输入"(单独的 i 变成 I)。
     * auto=true 且设置里开了自动纠错时,不在词库里的词换成最可能的纠正。
     * 调用者负责之后刷新候选栏(showNextWords / clearCandidates)。
     */
    private fun commitEnglishWord(ic: InputConnection, auto: Boolean, trailing: String) {
        val typed = composing.toString()
        var text = typed
        val skipAuto = noAutoWord == typed   // 刚退格还原出来的原词,这次保持原样
        noAutoWord = null
        var fixed = false
        if (candidatesFor == typed && candidates.isNotEmpty()) {
            val first = candidates[0]
            if (first.kind == 0) text = first.text
            // 带重音的词(café)不在纠错范围内,免得被改回 cafe
            if (auto && !skipAuto && typed.length >= 3 && typed.all { it.code < 128 } &&
                DictConfig.autoCorrect(applicationContext)
            ) {
                // 只在有把握时自动改(只差一个字母且明显比第二名好,或我以前选过);没把握的只留在候选里
                val fix = candidates.firstOrNull { it.kind == 1 }
                val known = englishEngine?.isKnown(typed.lowercase()) ?: true
                if (fix != null && fix.sure && !known) {
                    text = fix.text
                    fixed = text != typed
                }
            }
        }
        commitTo(ic, text + trailing)
        autoFix = if (fixed) AutoFix(typed, text, trailing) else null
        composing.clear()
        learnEnglish(text)
        candidates = emptyList()
        candidatesFor = ""
        queryGen++
    }

    /** 点了英文候选(补全、纠错或联想):上屏(不补空格),然后给出下一个词的联想。 */
    private fun pickEnglish(ic: InputConnection, c: Candidate) {
        val typedCode = composing.toString().lowercase()
        ic.beginBatchEdit()
        commitTo(ic, c.text)   // 选完不自动补空格,要空格自己按
        composing.clear()
        learnEnglish(c.text)
        learnEnglishPick(typedCode, c.text)
        candidates = emptyList()
        candidatesFor = ""
        queryGen++
        ic.endBatchEdit()
        softSpace = false
        showNextWords()
        afterCommit()
    }

    /**
     * 点选了英文候选:记下"打了 typedCode、选了这个词",下次打同样的前缀,选过的词排在最前面(和拼音 / 笔画一样)。
     * 只记点选的补全 / 改正(联想没有输入前缀,不记);密码框、不让学习的输入框不记。
     */
    private fun learnEnglishPick(typedCode: String, word: String) {
        if (!allowLearn || typedCode.isEmpty() || word.isEmpty()) return
        for (ch in word) if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'')) return
        UserData.englishPick(applicationContext).learn(typedCode, word.lowercase())
    }

    /** 记录这个词(和它跟在上一个词后面这件事),并把它记为"上一个词"。非字母内容会让联想断开。 */
    private fun learnEnglish(word: String) {
        var letters = word.isNotEmpty()
        for (ch in word) {
            if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\'')) {
                letters = false
                break
            }
        }
        if (!letters) {
            prevWord = null
            return
        }
        val lower = word.lowercase()
        if (allowLearn) {
            val known = englishEngine?.isKnown(lower) ?: false
            UserData.english(applicationContext).learn(prevWord, word, known)
        }
        prevWord = lower
    }

    /** 显示上一个词之后的联想词;没有就把候选栏清空(工具栏回来)。 */
    private fun showNextWords() {
        main.removeCallbacks(assocClear)
        val eng = englishEngine
        val prev = prevWord
        if (eng == null || prev == null || composing.isNotEmpty()) {
            applyCandidates("", emptyList())
            return
        }
        val gen = ++queryGen
        worker.execute {
            val list = try {
                eng.nextWords(prev)
            } catch (t: Throwable) {
                emptyList()
            }
            main.post {
                if (gen == queryGen && composing.isEmpty()) {
                    applyCandidates("", list)
                    if (list.isNotEmpty()) {
                        main.removeCallbacks(assocClear)
                        main.postDelayed(assocClear, 6000)
                    }
                }
            }
        }
    }

    /** 拼音/笔画:选了这个候选,记一笔(选得越多排得越靠前)。 */
    private fun learnChinese(c: Candidate) {
        if (!allowLearn || composing.isEmpty()) return
        val e = currentEngine() ?: return
        val typed = composing.substring(0, c.consumed.coerceIn(1, composing.length)).replace("'", "")
        if (typed.isNotEmpty()) {
            e.learn(typed, c.text)
            trackWordPiece(e, typed, c)
            // 选的是整句:句子里相邻的两个词,记成「后一个接在前一个后面」(下次整句里更倾向这样断词)
            val ws = (e as? PinyinEngine)?.sentenceWords(typed, c.text)
            if (ws != null && ws.size >= 2) {
                val app = applicationContext
                worker.execute {
                    val ch = UserData.chain(app)
                    for (k in 0 until ws.size - 1) ch.learn(ws[k], ws[k + 1])
                }
            }
        }
    }

    /** 记下这一段;输入中途改过(退格、接着打字)就不是「同一次连续选词」,重新开始。 */
    private fun trackWordPiece(e: Engine, typed: String, c: Candidate) {
        val tail = wordTail
        if (tail != null && composing.toString() != tail) {
            wordCodes.clear()
            wordTexts.clear()
        }
        if (e is PinyinEngine && mode == Mode.PINYIN && c.kind == 0) {
            wordCodes.add(typed)
            wordTexts.add(c.text)
        } else {
            wordCodes.clear()
            wordTexts.clear()
        }
    }

    /** 选完一段、这一段的拼音已经从组合区删掉之后调用:这次输入选完了,而且连续选了不止一段,就造词(放后台线程)。 */
    private fun afterPick() {
        resetFilter()   // 这一段选完了:笔筛和笔画都复位,下一段(要是还有)重新来
        if (wordCodes.isEmpty()) {
            wordTail = null
            return
        }
        if (composing.isNotEmpty()) {
            wordTail = composing.toString()
            return
        }
        val codes = ArrayList(wordCodes)
        val pieces = ArrayList(wordTexts)
        wordCodes.clear()
        wordTexts.clear()
        wordTail = null
        if (codes.size >= 2 && allowLearn) {
            val e = currentEngine() as? PinyinEngine ?: return
            worker.execute { e.makeWord(codes, pieces) }
        }
    }

    // ------------------------------------------------------------ 输入翻译

    /** 翻译开着时的假输入连接:只实现本输入法会用到的几个操作,其余(读文字等)交给真的输入连接。 */
    private inner class TransIc(target: InputConnection) : InputConnectionWrapper(target, false) {
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            transBuf.append(text)
            transChanged()
            return true
        }

        // 拼音字母 / 正在打的英文词只显示在候选栏上方的预览条里,不进翻译框,也不进目标输入框
        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true

        override fun setComposingRegion(start: Int, end: Int): Boolean = true

        override fun finishComposingText(): Boolean = true

        override fun beginBatchEdit(): Boolean = true

        override fun endBatchEdit(): Boolean = true

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            // 翻译框已经空了(例如点过「完成」):退格直接删目标输入框里的内容,不用关掉翻译
            if (transBuf.isEmpty()) return super.deleteSurroundingText(beforeLength, afterLength)
            transDeleteBack(beforeLength)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_DEL && transBuf.isEmpty()) return super.sendKeyEvent(event)
            if (event.action != KeyEvent.ACTION_DOWN) return true
            when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> transDeleteBack(1)
                KeyEvent.KEYCODE_ENTER -> transFinish()
            }
            return true   // 方向键等在翻译框里没有意义
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            transFinish()
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? =
            transBuf.takeLast(n.coerceAtLeast(0)).toString()

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence? = ""

        /** 英文自动大写:翻译框里一句话结束(. ! ? 后面跟着空格)了,下一个字母才大写。 */
        override fun getCursorCapsMode(reqModes: Int): Int {
            var i = transBuf.length - 1
            if (i < 0) return 0
            var spaces = 0
            while (i >= 0 && (transBuf[i] == ' ' || transBuf[i] == '\n')) {
                i--
                spaces++
            }
            if (i < 0 || spaces == 0) return 0
            val c = transBuf[i]
            val end = c == '.' || c == '!' || c == '?' || c == '。' || c == '！' || c == '？'
            return if (end) android.text.TextUtils.CAP_MODE_SENTENCES and reqModes else 0
        }
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (e: Exception) {
            true   // 查不了就当有网,真发请求试试
        }
    }

    /** 没网时才挂:系统在网络可用的那一刻回调一次(不轮询),回来后重试当前这句,然后立刻摘掉。 */
    private fun watchNetwork() {
        if (transNetCb != null) return
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                private fun retry() {
                    main.post {
                        if (transNetCb == null || !isOnline()) return@post   // 还没真正联网:接着等,不重复挂
                        unwatchNetwork()
                        if (transActive && transBuf.isNotBlank() && transStatus == TranslateBarView.STATUS_FAILED) {
                            startTranslate()
                        }
                    }
                }

                override fun onAvailable(network: Network) = retry()

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = retry()
            }
            transNetCb = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            transNetCb = null
        }
    }

    private fun unwatchNetwork() {
        val cb = transNetCb ?: return
        transNetCb = null
        try {
            (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            // 已经摘掉了
        }
    }

    /**
     * 功能页「翻译微软 / 翻译谷歌」两个键:
     *  - 这个引擎正开着 → 关掉输入翻译;
     *  - 没开,或开着的是另一个引擎 → 把它设为主用并打开(正开着时当前这句用新引擎重翻)。
     * 翻不了就提示失败,不会自动换另一个引擎。
     */
    private fun onTransKey(engine: String) {
        val cur = DictConfig.translateEngine(applicationContext)
        if (transOn && cur == engine) {
            setTransOn(false)
            return
        }
        DictConfig.setTranslateEngine(applicationContext, engine)
        if (!transOn) {
            setTransOn(true)
            return
        }
        applyTransState()
        if (transActive && transBuf.isNotBlank()) {
            main.removeCallbacks(transRun)
            transGen++
            transInflight = null
            transSrc = ""
            startTranslate()
        }
    }

    /** 功能页只有一个翻译键是绿的:当前选的引擎。 */
    private fun updateTransButtons() {
        val eng = DictConfig.translateEngine(applicationContext)
        settingsPanel?.filledId = when {
            !transOn -> -1
            eng == Translator.GOOGLE -> SettingsPanelView.ID_TRANS_GOOGLE
            else -> SettingsPanelView.ID_TRANS_MS
        }
    }

    private fun transUi() {
        transBar?.setContent(
            transBuf.toString(), Translator.pairs[transPair].label, transStatus,
            if (transStatus == TranslateBarView.STATUS_FAILED && isOnline()) Translator.lastFail else "",
            Translator.lastColo,
        )
    }

    /** 翻译开关 / 当前输入框是否可用 变了:显示或隐藏翻译框,悬浮条换色。「翻译微软 / 翻译谷歌」按钮的变色由 settingsPanel.filledId 负责。 */
    private fun applyTransState() {
        warmTranslate()
        updateTransButtons()
        transUi()
        val changed = Palette.translating != transActive
        val barVisible = transBar?.visibility == View.VISIBLE
        if (!changed && barVisible == transActive) return   // 没变化(每次打开键盘都会走到这里):不重算、不重画
        Palette.translating = transActive
        transBar?.visibility = if (transActive) View.VISIBLE else View.GONE
        // 键盘配色不再随翻译状态变,所以不用重算键盘 / 候选栏 / 各面板(省电);只刷新翻译框和悬浮条
        transBar?.refresh()
        floatHandle?.refresh()
        // 多出 / 少了一行,键盘整体高度变了:悬浮模式要重新摆一次位置
        boxView?.post {
            applyBoxSize()
            inputRoot?.requestLayout()
        }
    }

    /**
     * 翻译打开时,提前在后台把到翻译服务器的连接(域名解析 + TLS 握手)建好并放进连接池,
     * 这样第一句翻译不用再等握手。只发一个很小的 HEAD 请求;经 Worker 的 25 秒内最多一次(连接池 30 秒就关空闲连接),
     * 直连的 4 分钟内最多一次;没开翻译 / 没网时不发。
     */
    private fun warmTranslate() {
        if (!transActive || !isOnline()) return
        val primary = DictConfig.translateEngine(applicationContext)
        Translator.load(applicationContext)
        Translator.warm(primary)
    }

    private var typeWarmAt = -8_000L   // 上次因为打字检查预热的时刻(elapsedRealtime)

    /**
     * 翻译框里有了没翻过的原文、要等 0.6 秒才发请求时,顺手把连接预热好:握手藏在这 0.6 秒里。
     * 每 8 秒最多检查一次,免得每个按键都去读设置和查网络;要不要真发 HEAD 由 Translator.warm 按间隔决定。
     */
    private fun warmOnTyping() {
        val now = SystemClock.elapsedRealtime()
        if (now - typeWarmAt < 8_000L) return
        typeWarmAt = now
        warmTranslate()
    }

    private fun setTransOn(on: Boolean) {
        if (on == transOn) return
        DictConfig.setTranslateOn(applicationContext, on)
        transOn = on
        val was = transActive
        transActive = on && transAllowed
        if (was && !transActive) {
            // 关掉时:已经翻出来的译文留在输入框里,翻译框里没翻的原文放弃
            transReset(finishTarget = true)
        }
        applyTransState()
        if (was != transActive) refreshLayout(animate = false)   // 回车键标签跟着变
    }

    /** 翻译框里的原文变了(上屏 / 退格):停 0.6 秒再翻,连续打字不会每个字都联网。同一句翻过的直接用缓存。 */
    private fun transChanged() {
        transGen++
        transInflight = null
        main.removeCallbacks(transRun)
        val filled = transBuf.isNotEmpty()
        if (filled != transFilled) {
            transFilled = filled
            refreshLayout(animate = false)
        }
        if (transBuf.isBlank()) {
            transStatus = TranslateBarView.STATUS_NONE
            clearShown()
            transUi()
            return
        }
        val src = transBuf.toString()
        val hit = Translator.cached(src, Translator.pairs[transPair])
        if (hit != null) {
            transStatus = TranslateBarView.STATUS_NONE
            transSrc = src
            writeShown(hit)
        } else {
            warmOnTyping()   // 握手藏在下面这 0.6 秒的等待里
            main.postDelayed(transRun, TRANS_DEBOUNCE_MS)
        }
        transUi()
    }

    private fun transDeleteBack(count: Int) {
        var n = count
        var changed = false
        while (n > 0 && transBuf.isNotEmpty()) {
            val len = transBuf.length
            // 别把一个表情 / 生僻字(两个 char)删成半个
            val cut = if (len >= 2 && Character.isLowSurrogate(transBuf[len - 1]) && Character.isHighSurrogate(transBuf[len - 2])) 2 else 1
            transBuf.setLength(len - cut)
            changed = true
            n--
        }
        if (changed) transChanged()
    }

    /** 把译文写进目标输入框,当作组合区(带下划线),下一次译文来了直接替换它。 */
    private fun writeShown(t: String) {
        val real = realIc() ?: return
        lastOwnEditAt = SystemClock.uptimeMillis()   // 这次改动是我们自己的,别当成用户挪了光标
        real.setComposingText(t, 1)
        transShown = t
    }

    private fun clearShown() {
        if (transShown.isNotEmpty()) {
            val real = realIc()
            if (real != null) {
                lastOwnEditAt = SystemClock.uptimeMillis()
                real.setComposingText("", 1)
            }
        }
        transShown = ""
        transSrc = ""
    }

    private fun startTranslate() {
        if (!transActive) return
        val src = transBuf.toString()
        if (src.isBlank() || transInflight == src) return
        val pair = Translator.pairs[transPair]
        val hit = Translator.cached(src, pair)
        if (hit != null) {
            onTranslated(src, TransResult(hit, "cache"))
            return
        }
        if (!isOnline()) {
            // 没网:不发请求(省得空等超时),标「翻译失败」,等网络回来自动重试一次
            transStatus = TranslateBarView.STATUS_FAILED
            transFinishing = false
            transUi()
            watchNetwork()
            return
        }
        val gen = ++transGen
        transInflight = src
        transStatus = TranslateBarView.STATUS_LOADING
        transUi()
        val primary = DictConfig.translateEngine(applicationContext)
        Translator.load(applicationContext)
        try {
            netPool.execute {
                if (gen != transGen) return@execute   // 排队期间原文已经变了
                val r = try {
                    Translator.translate(src, pair, primary) { gen != transGen }
                } catch (t: Throwable) {
                    null
                }
                main.post { if (gen == transGen && transActive) onTranslated(src, r) }
            }
        } catch (e: Exception) {
            // 线程池已关闭(服务正在销毁)
            transInflight = null
            transFinishing = false
            transStatus = TranslateBarView.STATUS_NONE
        }
    }

    private fun onTranslated(src: String, r: TransResult?) {
        transInflight = null
        if (r == null) {
            // 选中的引擎没翻成:保留原来的译文和翻译框里的原文,点「完成」会再试一次
            transStatus = TranslateBarView.STATUS_FAILED
            transFinishing = false
            transUi()
            return
        }
        transStatus = TranslateBarView.STATUS_NONE
        transSrc = src
        writeShown(r.text)
        transUi()
        if (transFinishing) {
            transFinishing = false
            transFinishNow()
        }
    }

    /** 点了「完成」/ 回车:译文已经是最新的就直接收尾;还没翻出来(刚打完字就点)就等它回来再收尾。 */
    private fun transFinish() {
        if (!transActive) return
        main.removeCallbacks(transRun)
        val src = transBuf.toString()
        if (src.isBlank() || (src == transSrc && transShown.isNotEmpty())) {
            transFinishNow()
            return
        }
        transFinishing = true
        startTranslate()   // 命中缓存会在里面直接收尾;否则等 onTranslated 回来再收尾
    }

    /** 译文留在目标输入框里(取消组合区的下划线),翻译框清空,输入结束。 */
    private fun transFinishNow() {
        unwatchNetwork()
        main.removeCallbacks(transRun)
        transGen++
        transInflight = null
        transFinishing = false
        if (transShown.isNotEmpty()) {
            val real = realIc()
            if (real != null) {
                lastOwnEditAt = SystemClock.uptimeMillis()
                real.finishComposingText()
            }
        }
        transBuf.clear()
        transShown = ""
        transSrc = ""
        transStatus = TranslateBarView.STATUS_NONE
        if (transFilled) {
            transFilled = false
            refreshLayout(animate = false)
        }
        transUi()
    }

    /** 翻译框里的 ×:原文和目标输入框里的译文一起清掉。 */
    private fun transClear() {
        unwatchNetwork()
        main.removeCallbacks(transRun)
        transGen++
        transInflight = null
        transFinishing = false
        if (composing.isNotEmpty()) {
            composing.clear()
            dropPending()
            queryGen++
            applyCandidates("", emptyList())
        }
        transBuf.clear()
        clearShown()
        transStatus = TranslateBarView.STATUS_NONE
        if (transFilled) {
            transFilled = false
            refreshLayout(animate = false)
        }
        transUi()
    }

    /** 不碰界面地结束这一次翻译:换了输入框 / 键盘关了 / 开关关了 / 用户点了别处。finishTarget:顺便取消目标框里译文的组合状态。 */
    private fun transReset(finishTarget: Boolean) {
        unwatchNetwork()
        main.removeCallbacks(transRun)
        transGen++
        transInflight = null
        transFinishing = false
        if (finishTarget && transShown.isNotEmpty()) {
            try {
                realIc()?.finishComposingText()
            } catch (e: Exception) {
                // 输入连接已经失效
            }
        }
        transBuf.clear()
        transShown = ""
        transSrc = ""
        transStatus = TranslateBarView.STATUS_NONE
        transFilled = false
    }

    /** 翻译框左边的方向长条里选了一个方向:框里有字就马上按新方向重翻。 */
    private fun transSetLang(index: Int) {
        if (index !in Translator.pairs.indices || index == transPair) return
        transPair = index
        DictConfig.setTranslatePair(applicationContext, transPair)
        main.removeCallbacks(transRun)
        transGen++
        transInflight = null
        transSrc = ""
        transStatus = TranslateBarView.STATUS_NONE
        transUi()
        if (transBuf.isNotBlank()) startTranslate()
    }

    // ------------------------------------------------------------ 其他

    private fun kbState() = KbState(
        if (transActive && transBuf.isNotEmpty()) "完成" else enterLabel,   // 翻译框有字时,回车键 = 完成
        shift, composing.isNotEmpty(), selecting, shiftLock, filterActive(), exactActive(),
    )

    private fun refreshLayout(animate: Boolean) {
        // 笔画用户(最近用的中文方式是笔画)不要词块行:候选行贴着预览的笔画;拼音有。切换中英文不变,所以不会跳
        val wantChunk = chineseMode != Mode.STROKE
        val wantRead = false   // 词块行的字上方不再放拼音:拼音改在预览条里自动补全显示(声调读音照常算,预览用)
        if (BarRows.chunk != wantChunk || BarRows.read != wantRead) {
            val readChanged = BarRows.read != wantRead
            BarRows.chunk = wantChunk
            BarRows.read = wantRead
            if (!wantChunk) resetChunks() else if (readChanged) pushChunks()
            applySizeLive()
            inputRoot?.requestLayout()
        }
        if (mode == Mode.SETTINGS) refreshTradKey()   // 设置页没显示时不用刷它(每个词开头/结尾都会走到这里);弹出键盘、切简繁时另有调用,打开设置页时会走这一行
        warmUp()
        val kb = keyboardView ?: return
        candidateBar?.setActiveTool(
            when (mode) {
                Mode.EMOJI -> CandidateBarView.TOOL_EMOJI
                Mode.EDIT -> CandidateBarView.TOOL_EDIT
                Mode.CLIPBOARD -> CandidateBarView.TOOL_CLIPBOARD
                Mode.SETTINGS -> CandidateBarView.TOOL_SETTINGS
                Mode.KEYBOARD -> CandidateBarView.TOOL_SWITCH_IME
                else -> -1
            },
        )
        when (mode) {
            Mode.EMOJI -> showPanel(emojiPanel, animate)
            Mode.SYMBOL -> showPanel(symbolPanel, animate)
            Mode.CLIPBOARD -> {
                clipPanel?.setSensitive(sensitiveClipTs)
                clipPanel?.setWipe(clipWipe)
                clipPanel?.setSyncStatus(ClipSync.statusLine(applicationContext))
                clipPanel?.setLocked(locked.toSet())
                clipPanel?.setItems(clips.toList())
                clipPanel?.setTrash(trash.toList())
                showPanel(clipPanel, animate)
            }
            Mode.SETTINGS -> showPanel(settingsPanel, animate)
            Mode.KEYBOARD -> {
                choicePanel?.selectedId = when (textMode) {
                    Mode.STROKE -> SettingsPanelView.ID_STROKE
                    Mode.ENGLISH -> SettingsPanelView.ID_ENGLISH
                    else -> SettingsPanelView.ID_PINYIN
                }
                showPanel(choicePanel, animate)
            }
            else -> {
                emojiPanel?.visibility = View.GONE
                symbolPanel?.visibility = View.GONE
                clipPanel?.visibility = View.GONE
                settingsPanel?.visibility = View.GONE
                choicePanel?.visibility = View.GONE
                kb.visibility = View.VISIBLE
                candidateBar?.visibility = View.VISIBLE   // 打字页/编辑页/数字页:候选栏照常显示
                kb.setLayout(Layouts.build(mode, kbState(), isWide()), false)
            }
        }
    }

    /** 面板和键盘同一时间只显示一个,高度相同,所以切换时不会跳动。 */
    private fun showPanel(panel: PanelView?, animate: Boolean) {
        if (panel == null) return
        keyboardView?.visibility = View.GONE
        // 盖住候选栏的面板(功能/键盘选择/表情/符号/剪贴板)把候选栏收起来,和整个键盘一样大
        candidateBar?.visibility = if (panel.coversCandidateBar) View.GONE else View.VISIBLE
        for (p in listOf<PanelView?>(emojiPanel, symbolPanel, clipPanel, settingsPanel, choicePanel)) {
            if (p !== panel) p?.visibility = View.GONE
        }
        val wasVisible = panel.visibility == View.VISIBLE
        panel.visibility = View.VISIBLE
        if (!wasVisible) panel.onShow(false)   // 不做滑入/淡入动画,直接显示
    }

    /** 系统剪贴板当前的文字(跳过非文字、被标记为敏感的内容如密码管理器复制的密码、空白和超长的);读不到返回 null。 */
    private fun readClipText(notify: Boolean = false, description: android.content.ClipDescription?): String? {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            val desc = description ?: return null
            if (!desc.hasMimeType("text/*")) return null
            if (desc.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) {
                if (notify) clipNotice("已复制敏感内容,到剪贴板页点一下粘贴")
                return null
            }
            val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return null
            if (text.isBlank()) return null
            if (text.length > MAX_CLIP_CHARS) {
                // 以前这里一声不响地丢掉;现在告诉你实际有多少字(网页里选一大片,字数常比看上去多得多)
                if (notify) clipNotice("这段文字有 ${text.length} 字,超过 $MAX_CLIP_CHARS 字的上限,没有收进剪贴板历史")
                return null
            }
            return text
        } catch (e: Exception) {
            if (notify) clipNotice("读取剪贴板失败:" + (e.message ?: e.javaClass.simpleName).take(60))
            return null   // 没有读取权限(例如当前不是默认输入法)时直接忽略
        }
    }

    private var clipToast: android.widget.Toast? = null

    private fun clipNotice(msg: String) {
        if (diag) AppLog.d("MyIme", "clip rejected: $msg")
        // 键盘开着:提示显示在候选栏上方那一行,几秒后自己消失,不跨进程;新的直接顶掉旧的
        if (candidateBar?.showNotice(msg, CLIP_NOTICE_MS) == true) return
        // 键盘没显示、或那一行放不下时,退回系统 Toast
        clipToast?.cancel()   // 连着几次提示只留最新一条,不排队(排队的提示会在屏幕上挂很久)
        clipToast = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).also { it.show() }
    }

    /**
     * 读取系统剪贴板,收进输入法自己的历史;开关「清空系统剪贴板」开着(默认)时,立刻把系统剪贴板清空:
     * 别的 app(含系统自带的)再去读系统剪贴板,读到的是空白;内容只存在输入法私有目录里,
     * 只有你在剪贴板页点那一条,才会输入到当前输入框。
     * 只清空确实收进来的文字;密码管理器标记为敏感的、超长的、非文字的内容不动(我们没存,清掉就丢了)。
     */
    private var lastClipTs = 0L   // 上次读过的那份系统剪贴板的时间戳

    /** 敏感状态只保留标记和时间戳;时间戳不可用时用 -1 表示「有,但无时间」。 */
    private fun updateSensitiveClip(hasSensitive: Boolean, timestamp: Long = 0L) {
        val next = if (!hasSensitive) 0L else if (timestamp > 0L) timestamp else -1L
        if (sensitiveClipTs == next) return
        sensitiveClipTs = next
        clipPanel?.setSensitive(next)
    }

    private fun setSensitiveClipState(hasSensitive: Boolean) {
        updateSensitiveClip(hasSensitive)
    }

    private fun captureClipboardNow(fromListener: Boolean = true) {
        val desc = try {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClipDescription
        } catch (e: Exception) {
            null
        }
        val ts = desc?.timestamp ?: 0L
        val sensitive = desc?.hasMimeType("text/*") == true &&
            desc.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        updateSensitiveClip(sensitive, ts)
        // 键盘弹出时的补读:同一时间戳不再读正文;敏感内容只更新占位状态,不触碰正文。
        if (sensitive) {
            if (ts != 0L) lastClipTs = ts
            if (fromListener) clipNotice("已复制敏感内容,到剪贴板页点一下粘贴")
            return
        }
        if (!fromListener && ts != 0L && ts == lastClipTs) return
        if (ts != 0L) lastClipTs = ts
        val text = readClipText(notify = fromListener, description = desc)
        if (text == null) return
        if (!clipWipe && !fromListener && text == lastSysClip) return   // 开关关着:系统剪贴板里还是上次收过的,别又顶到最前
        lastSysClip = if (clipWipe) null else text
        addClip(text)
        if (clipWipe) wipeSystemClip()
    }

    /** 收进历史最前面(已经在最前面就什么都不动),超过 500 条挤掉最旧的。 */
    private fun addClip(text: String) {
        if (clips.firstOrNull() == text) return
        clips.remove(text)
        clips.add(0, text)
        learnCopiedEnglish(text)
        while (clips.size > 500) {
            // 挤掉最旧的没上锁的;500 条全上了锁就只好不收这一条
            val i = clips.indexOfLast { it !in locked }
            clips.removeAt(if (i >= 0) i else 0)
        }
        // 总字数也有上限:历史整份加密重写,字数太多每次保存都费电、费内存。超了就从最旧的、没上锁的开始挤掉;
        // 只剩最新这一条(或剩下的全上了锁)就不再挤
        var total = 0
        for (c in clips) total += c.length
        while (total > MAX_CLIP_TOTAL) {
            val i = clips.indexOfLast { it !in locked }
            if (i <= 0) break
            total -= clips[i].length
            clips.removeAt(i)
        }
        markClips(clipsChanged = true, trashChanged = false, urgent = true)
        if (mode == Mode.CLIPBOARD) clipPanel?.setItems(clips.toList())
    }

    private val enWordRe = Regex("(?<![A-Za-z0-9_'])[A-Za-z]+(?:'[A-Za-z]+)*(?![A-Za-z0-9_])")

    /**
     * 复制了英文:里面的英文词当作「我选过的词」,以后打英文补全时排在前面(和点选候选同一套规则,记在 englishPick)。
     * 只在复制那一刻做一次(后台线程),不碰输入框。网址 / 邮箱、带数字的串、驼峰或乱码样的串不收;
     * 「记录并使用我的用词」关着不记;密码管理器标了敏感的内容在 readClipText 里就已经不收了。
     */
    private fun learnCopiedEnglish(text: String) {
        val app = applicationContext
        if (!DictConfig.learn(app)) return
        if (text.contains("://") || text.contains('@')) return
        ioPool.execute {
            try {
                val pick = UserData.englishPick(app)
                val seen = HashSet<String>()
                for (m in enWordRe.findAll(text)) {
                    val w = m.value
                    if (w.length < 2 || w.length > 32) continue
                    var odd = false
                    for (i in 1 until w.length) {
                        if (w[i].isUpperCase() && w[i - 1].isLowerCase()) { odd = true; break }
                    }
                    if (odd) continue
                    val lw = w.lowercase()
                    if (!seen.add(lw)) continue
                    pick.learn(lw, lw)
                    if (seen.size >= MAX_COPY_WORDS) break
                }
            } catch (e: Exception) {
                // 学不进去不影响复制
            }
        }
    }

    private fun wipeSystemClip() {
        setSensitiveClipState(false)
        try {
            ownClipClearAt = SystemClock.uptimeMillis()
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            if (android.os.Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip()
            else cm.setPrimaryClip(android.content.ClipData.newPlainText("", ""))   // 清空后系统会再通知一次,读到的是空白,不会重复收录
        } catch (e: Exception) {
            // 清不掉就算了(例如当前不是默认输入法)
        }
    }

    // 自动大写:上屏后不立刻问输入框(网页输入框的文字是异步更新的,立刻问会拿到旧内容)。
    // 标记「待判断」,等输入框回调 onUpdateSelection 时再判断一次;个别输入框不回调,150ms 后兜底判断一次(一次性,不循环)。
    private var capsPending = false
    private val capsFallback = Runnable { evalCaps() }

    private fun afterCommit() {
        if (mode != Mode.ENGLISH) return
        if (shiftLock) return   // 锁定大写:一直大写,不自动变回
        if (composing.isNotEmpty() || secureField) {
            // 正在打词(字母在预览条里)或密码框:不用问输入框,直接是小写
            capsPending = false
            main.removeCallbacks(capsFallback)
            if (shift) {
                shift = false
                refreshLayout(animate = false)
            }
            return
        }
        capsPending = true
        main.removeCallbacks(capsFallback)
        main.postDelayed(capsFallback, 150L)
    }

    private fun evalCaps() {
        capsPending = false
        main.removeCallbacks(capsFallback)
        if (mode != Mode.ENGLISH || shiftLock) return
        val want = capsWanted(currentInputEditorInfo)
        if (want != shift) {
            shift = want
            refreshLayout(animate = false)
        }
    }

    private fun capsWanted(info: EditorInfo?): Boolean {
        if (info == null || secureField) return false
        // 正在打一个词:字母不在输入框里(只在预览条),光标前的文字还是上一句的样子,不能据此判断,否则打一个字母后会一直保持大写
        if (composing.isNotEmpty()) return false
        val ic = currentInputConnection ?: return false
        // 输入框是空的(或光标在最前面)不自动大写;只在打完一句话之后下一个字母才自动大写
        if (ic.getTextBeforeCursor(1, 0).isNullOrEmpty()) return false
        return ic.getCursorCapsMode(info.inputType) != 0
    }

    /** 返回 null 表示没有特殊动作,键盘上显示回车图标。 */
    private fun enterLabelFor(info: EditorInfo): String? {
        val custom = info.actionLabel?.toString()
        if (!custom.isNullOrBlank()) return custom
        if ((info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return null
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "前往"
            EditorInfo.IME_ACTION_SEARCH -> "搜索"
            EditorInfo.IME_ACTION_SEND -> "发送"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            EditorInfo.IME_ACTION_PREVIOUS -> "上一项"
            EditorInfo.IME_ACTION_DONE -> "完成"
            else -> null
        }
    }
}
