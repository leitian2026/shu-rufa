package com.example.myime

import android.content.Context

/**
 * consumed:这个候选消耗了输入串的前几个字符(拼音分段上屏时,剩余部分继续留在组合区)。
 * show:候选栏上显示的字(null = 显示 text)。接着改过的块往后打字时,后面的候选只显示尾巴那个字 / 词,选中仍然上屏整句 text。
 * kind:只有英文用到。0 = 原样输入或补全,1 = 纠错,2 = 联想(下一个词),3 = 跟在中文候选词后面的表情(拼音/笔画用)。
 */
/**
 * sure:只给英文纠错(kind 1)用——这个改正有把握(只差一个字母,而且明显比第二名好,或者我以前选过它),空格自动改正才会用它;
 * 没把握的只放在候选里,不自动替换。
 */
class Candidate(val text: String, val consumed: Int, val kind: Int = 0, val show: String? = null, val sure: Boolean = false)

interface Engine {
    fun query(code: String): List<Candidate>

    /** 用户选了这个候选:code 是选它时已输入的编码(拼音不含分词符),用于词频学习。 */
    fun learn(code: String, text: String) {}
}

private const val TAG = "MyIme"

/** 第一个 >= target 的位置(keys 必须已排序)。 */
internal fun lowerBound(keys: Array<String>, target: String): Int {
    var lo = 0
    var hi = keys.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (keys[mid] < target) lo = mid + 1 else hi = mid
    }
    return lo
}

/**
 * 把"消耗了 letters 个字母"换算成原始输入(含分词用的 ')里的字符数。
 * 如果后面紧跟着一个 ',一并消耗掉。
 */
private fun rawConsumed(raw: String, totalLetters: Int, letters: Int): Int {
    if (letters >= totalLetters) return raw.length
    var n = 0
    for (i in raw.indices) {
        if (raw[i] != '\'') {
            n++
            if (n == letters) {
                var j = i + 1
                if (j < raw.length && raw[j] == '\'') j++
                return j
            }
        }
    }
    return raw.length
}

/**
 * 由 compact 和各音节长度算出每条的首字母串。复用一个字符缓冲区,每条只产生一个 String。
 * 文本加载和二进制缓存读取共用。
 */
internal fun buildInitials(compact: Array<String>, sylLens: ByteArray, sylStart: IntArray): Array<String> {
    val out = Array(compact.size) { "" }
    var buf = CharArray(64)
    for (i in compact.indices) {
        val c = compact[i]
        val a = sylStart[i]
        val b = sylStart[i + 1]
        if (b - a > buf.size) buf = CharArray((b - a) * 2)
        var pos = 0
        var n = 0
        for (k in a until b) {
            buf[n++] = c[pos]
            pos += sylLens[k].toInt()
        }
        out[i] = String(buf, 0, n)
    }
    return out
}

/** 可增长的原始类型数组,加载词库时代替 ArrayList<Int> / ArrayList<Byte>,避免装箱。 */
internal class IntBuf(cap: Int = 1024) {
    var a = IntArray(cap)
    var size = 0
    fun add(v: Int) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }
    fun toArray(): IntArray = a.copyOf(size)
}

internal class ByteBuf(cap: Int = 4096) {
    var a = ByteArray(cap)
    var size = 0
    fun add(v: Byte) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }
    fun toArray(): ByteArray = a.copyOf(size)
}

/**
 * 拼音引擎。
 * 匹配顺序:完整拼音精确 → 首字母精确 → 完整拼音前缀 → 首字母前缀,
 * 最后补充"只消耗输入前半段"的候选,这样可以连续打多个词再逐段选。
 * 输入里的 ' (分词键)表示用户指定的音节边界,候选必须在这些位置有音节分界。
 */
/** 引擎里「排好的下标顺序」的磁盘缓存读写(DictLoader 提供;内置样本没有词库文件就没有)。 */
interface OrderCache {
    fun load(name: String, n: Int): IntArray?
    fun save(name: String, order: IntArray)
}

class PinyinEngine(
    internal val texts: Array<String>,
    compact: Array<String>,
    initials: Array<String>,
    internal val sylLens: ByteArray,   // 每个词条的各音节字母数,连着存;sylStart[i] 到 sylStart[i+1] 是第 i 条的
    internal val sylStart: IntArray,
    internal val freqs: IntArray,
    private val user: UserFreq? = null,
    compactOrder: IntArray? = null,   // 已经排好的顺序(来自二进制缓存),给了就不用再排序
    initialOrder: IntArray? = null,
) : Engine {

    /** 上一个、上上个上屏的中文词(联想/排序的上下文),和我的"接词"习惯。服务端设置。 */
    @Volatile var prev: String? = null
    @Volatile var prev2: String? = null
    /**
     * 这一段输入开始时,光标前面紧挨着的中文(最多 8 个字,遇到非汉字就断开;"" = 读到了但光标前不是汉字,null = 没读到)。
     * 键盘服务在每段输入的第一个字母时读一次。prev / prev2 只记「通过本输入法上屏的词」,换了输入框、
     * 挪了光标、用别的方式输入过之后就断了,这个补上;见 contextText()。
     */
    @Volatile var cursorCtx: String? = null
    @Volatile var chain: UserChain? = null

    private val compactKeys: Array<String>
    internal val compactOf: Array<String> = compact

    /** 搭配模型(词库管理里装了才有)。整句转换时给相邻两个词的搭配加分;可以随时换上 / 去掉。 */
    @Volatile var gramPack: GramPack? = null
        set(v) {
            field = v
            if (sentenceLazy.isInitialized()) sentenceLazy.value.setGram(v)
        }

    /**
     * 联想用的「上一个词 → 下一个词 / 下一个字」小表(assets 里的 assoc.bin,从 Sunpinyin 语言模型预先算好)。
     * 有它,predictNext / predictWords 直接查表;没有(加载失败)才退回用搭配模型现场试探。
     */
    @Volatile var assocPack: AssocPack? = null

    // 整句输入:第一次要用时才建(只算一个总词频),不输长句就不占任何东西
    private val sentenceLazy = lazy {
        SentenceDecoder(compactKeys, compactIds, texts, freqs, sylLens, sylStart, compactOf, initialKeys, initialIds)
            .also { it.setGram(gramPack) }
    }
    private val sentence: SentenceDecoder get() = sentenceLazy.value

    /** 最近一次算出的整句候选和它们对应的输入(选了其中一句时,按词分别学习)。 */
    @Volatile private var lastSentences: List<SentenceDecoder.Result> = emptyList()
    @Volatile private var lastSentenceP: String? = null

    /** 模糊音:哪些规则打开了(Fuzzy.ZH 等按位或),0 = 全关。由键盘服务设置。 */
    @Volatile var fuzzyMask: Int = 0
    @Volatile private var fuzzyIdx: Fuzzy.Index? = null
    @Volatile private var fuzzyFailed = false
    private val fuzzyBuilding = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 排好的顺序的磁盘缓存;DictLoader 在引擎一造好就设上(早于任何一次联想 / 模糊音使用)。 */
    @Volatile var orderCache: OrderCache? = null

    /** 模糊音开着、但这会儿没生效时,给一句原因(显示在预览条右边的小字);正常生效或没开返回 null。 */
    fun fuzzyStatus(): String? {
        val m = fuzzyMask
        if (m == 0 || fuzzyIdx?.mask == m) return null
        if (fuzzyFailed) return "模糊音没生效:索引建立失败(内存不足)"
        return "模糊音索引建立中…"
    }

    private fun buildFuzzy(mask: Int) {
        if (!fuzzyBuilding.compareAndSet(false, true)) return
        try {
            val oc = orderCache
            val name = "fuzzy_$mask"
            var idx: Fuzzy.Index? = null
            val pre = try { oc?.load(name, texts.size) } catch (t: Throwable) { null }
            if (pre != null) {
                // 缓存里有排好的顺序:只重算折叠后的拼音,不再排序;任何问题都退回重新建
                idx = try { Fuzzy.Index.fromOrder(compactOf, sylLens, sylStart, mask, pre) } catch (t: Throwable) { null }
            }
            if (idx == null) {
                idx = Fuzzy.Index.build(compactOf, sylLens, sylStart, mask)
                try { oc?.save(name, idx.ids) } catch (t: Throwable) { /* 存不了只是下次再建一次 */ }
            }
            fuzzyIdx = idx
        } catch (t: Throwable) {
            fuzzyFailed = true   // 内存不够之类:这个词库实例里不再重试
            AppLog.w(TAG, "build fuzzy index failed", t)
        } finally {
            fuzzyBuilding.set(false)
        }
    }

    /**
     * 规范形索引。没开模糊音返回 null(并放掉旧索引);开了但还没建好:在后台线程建,这一次先不用模糊音。
     * 建好后下一次按键起生效。
     */
    private fun fuzzyIndex(): Fuzzy.Index? {
        val mask = fuzzyMask
        if (mask == 0) {
            if (fuzzyIdx != null) fuzzyIdx = null
            return null
        }
        val cur = fuzzyIdx
        if (cur != null && cur.mask == mask) return cur
        if (!fuzzyFailed && !fuzzyBuilding.get()) {
            Thread {
                // Thread.MIN_PRIORITY 在安卓上基本不起作用;这个索引现在不急着用(建好之前查询照常不用模糊音),放到后台 cgroup 去建
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                buildFuzzy(mask)
            }.apply {
                isDaemon = true
            }.start()
        }
        return null
    }

    /** 我自己造的词(连续选了几段拼成的新词);由键盘服务设置,没有就不查。 */
    @Volatile var words: UserWords? = null

    /**
     * 这次查询是不是已经过期(又有了更新的按键):由键盘服务在每次查询前设置。
     * 贵的几步(整句、混拼、拼错容错)开始前看一眼,过期了就不做了——结果反正会被丢掉。
     */
    var stale: (() -> Boolean)?
        get() = staleLocal.get()
        set(v) {
            staleLocal.set(v)
        }

    /**
     * stale 每个线程各存各的:只有设置它的那个线程(后台查询线程)读得到。
     * 以前是一个所有线程共用的字段:候选还没回来就按空格时,主线程同步查一次,会读到后台线程上一次留下的「已过期」函数,
     * 误以为自己被取消,跳过整句解码等步骤,第一候选就会变差。
     */
    private val staleLocal = ThreadLocal<(() -> Boolean)?>()

    /** 后台查询做完了:把这个线程上的过期函数清掉,免得后面别的任务(不带取消的查询)读到旧的。 */
    fun clearStale() {
        staleLocal.remove()
    }

    /** 拼错容错最近一次真的改对了:(用户打的输入, 改正后的拼音)。键盘用它在预览行给「是不是 xxx」;只有对得上当前输入才用。 */
    @Volatile var typoFix: Pair<String, String>? = null

    /**
     * 手指落点提示(0.49.0):每个字母键手指偏向哪个相邻键。只在提示对应的输入串正好等于这次查的串时才用(见 LeanHint.fits),
     * 对不上就当没有。键盘服务在每次查询前设置。
     */
    @Volatile var leanHint: LeanHint? = null

    /** 相邻键整句容错(37,见 [nearFix])开关,设置页里可关。默认开。 */
    @Volatile var nearKeyOn: Boolean = true

    // 相邻键整句容错的计数(只在内存里,调试日志开着时由服务打印):停下来后试了几次 / 打了几次分 / 采用了几次 / 其中手指偏向印证的几次
    @Volatile private var nearRuns = 0
    @Volatile private var nearScored = 0
    @Volatile private var nearHits = 0
    @Volatile private var nearLeanHits = 0

    /** 相邻键整句容错最少要多少个字母(服务据此决定要不要安排「停下来后再试」)。 */
    val nearMin: Int get() = NEAR_MIN

    fun nearStats(): String = "相邻键整句 试${nearRuns}次 打分${nearScored}次 采用${nearHits}次(偏向印证${nearLeanHits}次)"

    /**
     * 拼音每次最多给几个词候选(整句、联想、表情不算在内),默认 30。由键盘服务按设置页的「候选数量」设置;
     * 少一点:查询时挑选和候选栏都少做事;多一点:能翻到更靠后的词。限制在 10~100。
     */
    @Volatile var maxCandidates: Int = MAX
        set(v) {
            field = v.coerceIn(MIN_CANDIDATES, MAX_CANDIDATES)
        }

    private fun cancelled(): Boolean = stale?.invoke() == true

    /** 词库加载完后在后台线程调用:把第一次要用的东西先备好,第一次输长句时就不会卡一下。 */
    fun warmUp() {
        sentence                              // 建整句解码器(算一次总词频)
        Syllabary.segment("nihaoma")          // 音节表
        Typo.variants("nihoa", 1)
    }

    /**
     * 选了整句候选(typed 是打的拼音,text 是选的文字)时,返回这一句里的每个词;不是整句返回 null。
     * 键盘服务用它把相邻的词两两记进「词接词」记录。
     */
    fun sentenceWords(typed: String, text: String): Array<String>? {
        val sp = lastSentenceP ?: return null
        for (s in lastSentences) {
            if (s.text == text && s.letters <= sp.length && Syllabary.normalize(typed) == sp.substring(0, s.letters)) {
                return s.words
            }
        }
        return null
    }

    /** 整句切出来的一块:文字 + 它对应的拼音连写(不含分词符)。 */
    class Chunk(val text: String, val code: String)

    /**
     * 最近一次整句解码里,文字是 text 的那一句按词切开的结果;raw 必须就是那次解码的输入,否则返回 null。
     * 点候选栏上方的「词块」改词时用:每一块可以单独换词。
     */
    fun sentenceChunks(raw: String, text: String): List<Chunk>? {
        val sp = lastSentenceP ?: return null
        val p = Syllabary.normalize(raw.replace("'", ""))
        if (p != sp) return null
        for (s in lastSentences) {
            if (s.text != text || s.letters > sp.length || s.words.size != s.codes.size) continue
            val out = ArrayList<Chunk>(s.words.size)
            for (i in s.words.indices) out.add(Chunk(s.words[i], s.codes[i]))
            return out
        }
        return null
    }

    /**
     * 拼音连写正好是 code 的词(我造的词在前,再按我选过的 / 词频排),最多 max 个。
     * 点词块换词、拆成单字、合并时用;查的是整个词库,和整句候选里有没有这个词无关。
     */
    fun wordsFor(code: String, max: Int): List<String> {
        val p = code.replace("'", "")
        if (p.isEmpty() || max <= 0) return emptyList()
        val exact = LinkedHashSet<String>()
        val uw = words?.snapshot()
        if (uw != null) for (t in uw.exact(p)) exact.add(t)
        for (id in top(compactKeys, compactIds, p, p + '\u0000', emptyList(), null)) exact.add(texts[id])
        // 模糊音:打的拼音按开着的规则折叠后,查读音相近的词。常见音节(si / shi …)精确匹配就能塞满,所以不能「精确的排满了就不查」:
        // 先放前 EXACT_HEAD 个精确的,紧接着放最多 FUZZY_SLOTS 个模糊的,再接着放剩下的精确的、剩下的模糊的。
        val fuzzy = LinkedHashSet<String>()
        if (fuzzyMask != 0) {
            if (uw != null) {
                val ucn = Fuzzy.canon(p, fuzzyMask, Syllabary.segment(p))
                if (ucn != null) for (t in uw.folded(fuzzyMask).exactSkip(ucn.canon, p)) if (t !in exact) fuzzy.add(t)
            }
            val fi = fuzzyIndex()
            val cn = if (fi != null) Fuzzy.canon(p, fi.mask, Syllabary.segment(p)) else null
            if (fi != null && cn != null) {
                for (id in top(fi.keys, fi.ids, cn.canon, cn.canon + '\u0000', emptyList(), null, p)) {
                    if (texts[id] !in exact) fuzzy.add(texts[id])
                }
            }
        }
        if (fuzzy.isEmpty()) return if (exact.size <= max) ArrayList(exact) else ArrayList(exact).subList(0, max)
        val ex = ArrayList(exact)
        val fz = ArrayList(fuzzy)
        val res = LinkedHashSet<String>()
        val head = minOf(ex.size, 12)
        for (k in 0 until head) res.add(ex[k])
        for (t in fz) if (res.size < max && res.size < head + 14) res.add(t)
        for (k in head until ex.size) if (res.size < max) res.add(ex[k])
        for (t in fz) if (res.size < max) res.add(t)
        return ArrayList(res)
    }

    /** 词库里有没有「拼音连写正好是 code、文字是 text」的词条;有就返回词条号,没有返回 -1。 */
    private fun dictFind(code: String, text: String): Int {
        var i = lowerBound(compactKeys, code)
        val end = lowerBound(compactKeys, code + '\u0000')
        while (i < end) {
            val id = compactIds[i]
            if (texts[id] == text) return id
            i++
        }
        return -1
    }

    /**
     * 造词:同一次输入里连续选了几段(typedCodes[i] 是第 i 段打的拼音,pieces[i] 是它选的字),拼起来是词库里没有的新词就记下来。
     * 每一段都得是词库里真实的读音和写法(用模糊音、拼错、简拼、联想词打出来的不算,免得记下错的拼音)。
     * 每段都是单字的第一次就可用;有多字词的段,拼成同样的词第二次才可用。放在后台线程调用。
     */
    fun makeWord(typedCodes: List<String>, pieces: List<String>) {
        val w = words ?: return
        if (typedCodes.size < 2 || typedCodes.size != pieces.size) return
        val whole = pieces.joinToString("")
        val chars = whole.codePointCount(0, whole.length)
        if (chars < UserWords.MIN_CHARS || chars > UserWords.MAX_CHARS) return
        var i = 0
        while (i < whole.length) {   // 只记汉字拼成的词
            val cp = whole.codePointAt(i)
            if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN) return
            i += Character.charCount(cp)
        }
        val codes = typedCodes.map { Syllabary.normalize(it) }   // jv 当作 ju 这类别写
        val syls = ArrayList<String>()
        var allSingle = true
        for (k in codes.indices) {
            val id = dictFind(codes[k], pieces[k])
            if (id < 0) return
            val a = sylStart[id]
            val b = sylStart[id + 1]
            if (b - a != pieces[k].codePointCount(0, pieces[k].length)) return   // 音节数和字数对不上的词条不处理
            var pos = 0
            for (x in a until b) {
                syls.add(codes[k].substring(pos, pos + sylLens[x]))
                pos += sylLens[x]
            }
            if (b - a != 1) allSingle = false
        }
        if (dictFind(codes.joinToString(""), whole) >= 0) return   // 词库里本来就有
        w.add(whole, syls.toTypedArray(), allSingle)
    }

    /** 提前建好模糊音索引(在后台线程调用,开着模糊音时才建),第一次输入就不用等。 */
    fun prepareFuzzy() {
        val m = fuzzyMask
        if (m != 0 && !fuzzyFailed && fuzzyIdx?.mask != m) buildFuzzy(m)
    }
    internal val compactIds: IntArray
    private val initialKeys: Array<String>
    internal val initialIds: IntArray

    init {
        val c = compactOrder ?: IdxSort.by(texts.size) { compact[it] }
        compactIds = c
        compactKeys = Array(c.size) { compact[c[it]] }
        val i = initialOrder ?: IdxSort.by(texts.size) { initials[it] }
        initialIds = i
        initialKeys = Array(i.size) { initials[i[it]] }
    }


    // 联想用:按词本身排序的下标。第一次要联想时才在后台算一次,不用联想就不占内存
    private val textOrder: IntArray by lazy {
        val oc = orderCache
        val pre = try { oc?.load("pinyin_text", texts.size) } catch (t: Throwable) { null }
        pre ?: IdxSort.by(texts.size) { texts[it] }.also { try { oc?.save("pinyin_text", it) } catch (t: Throwable) { /* 存不了只是下次再排一次 */ } }
    }
    private val textKeys: Array<String> by lazy {
        val o = textOrder
        Array(o.size) { texts[o[it]] }
    }

    /** 提前把联想要用的排序下标建好(在后台线程调用),第一次联想就不用现场排序。 */
    fun prepareFollowers() {
        textKeys.size
        indexReady = true
    }

    /** 按词排序的下标建好了:候选上方的读音才去查词库(没建好就不查,免得在查询线程上现场排序,拖慢候选)。 */
    @Volatile
    var indexReady = false
        private set

    /**
     * 词库里以 prefix 开头的词,去掉 prefix 后剩下的部分:我打过的在前(最近打的最靠前),其余按词频从高到低(最多 max 个,去重)。
     * 比如 prefix = "吃" → 饭、惊、力…… 只取剩余 1 到 4 个字的。
     */
    fun followers(prefix: String, max: Int): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val keys = textKeys
        val ord = textOrder
        val lo = lowerBound(keys, prefix)
        val hi = lowerBound(keys, prefix + '\uffff')
        if (hi <= lo) return emptyList()
        val pool = 48
        val bestId = IntArray(pool)
        val bestFreq = LongArray(pool)
        var size = 0
        val u = user?.takeIf { it.hasLearned() }
        for (j in lo until hi) {
            val id = ord[j]
            val rest = texts[id].length - prefix.length
            if (rest < 1 || rest > 4) continue
            // 我打过的词排在前面(最近打的最靠前),其余按词频;键 >= 2^45 的是我打过的,一定比词频大
            val mine = UserFreq.textRank(u, texts[id])
            val f = if (mine != 0L) mine else freqs[id].toLong()
            if (size == pool && f <= bestFreq[pool - 1]) continue
            var pos = if (size < pool) size else pool - 1
            while (pos > 0 && bestFreq[pos - 1] < f) {
                bestFreq[pos] = bestFreq[pos - 1]
                bestId[pos] = bestId[pos - 1]
                pos--
            }
            bestFreq[pos] = f
            bestId[pos] = id
            if (size < pool) size++
        }
        val rests = Array(size) { texts[bestId[it]].substring(prefix.length) }
        // 有搭配模型:候选池(词频前 48)里非「我打过的」按 搭配分 + 词频 重新排序——「今天」后面更常接的词排前面,而不只是词频高的;
        // 我打过的词仍然排在最前面,顺序不变。没有搭配模型:和以前完全一样
        val gp = gramPack
        val order: List<Int> = if (gp == null || size < 2) {
            (0 until size).toList()
        } else {
            var maxLf = 1.0
            for (k in 0 until size) if (bestFreq[k] < MINE_FLOOR) maxLf = maxOf(maxLf, Math.log(1.0 + bestFreq[k]))
            val sc = DoubleArray(size) { k ->
                if (bestFreq[k] >= MINE_FLOOR) 1e9 - k
                else gp.pairScore(prefix, rests[k]) + FREQ_WEIGHT * Math.log(1.0 + bestFreq[k]) / maxLf
            }
            (0 until size).sortedByDescending { sc[it] }
        }
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (k in order) {
            val r = rests[k]
            if (seen.add(r)) {
                out.add(r)
                if (out.size >= max) break
            }
        }
        return out
    }

    // 「下一个字」预测用的常用字:词库里的单字按词频取前 PRED_CHARS 个(去重,多音字只留一个)。第一次用时在后台线程算一次
    private val commonChars: Array<String> by lazy {
        val idx = ArrayList<Int>()
        for (i in texts.indices) {
            val t = texts[i]
            if (t.length == 1 && t[0].code in 0x4E00..0x9FFF) idx.add(i)
        }
        idx.sortByDescending { freqs[it] }
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (i in idx) {
            if (seen.add(texts[i])) {
                out.add(texts[i])
                if (out.size >= PRED_CHARS) break
            }
        }
        out.toTypedArray()
    }

    // 预测结果的小缓存(按上屏的词):同一个词反复接着打,不用再查几千次
    private val predictCache = object : LinkedHashMap<String, List<String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > 64
    }

    /**
     * 联想:key(刚上屏的词)后面最可能接的单个字。用搭配模型直接查「key 末尾 1~2 个字 + 常用字」的搭配分,取分高的前 max 个——
     * 比如「吃饭」→ 了、吗、没……,不要求词库里正好有「吃饭了」这个词条。
     * 有联想小表(assocPack)就直接查表(一次二分查找);没有才这样现场试探——没有搭配模型、搭配分都很低时返回空列表。
     * 试探是内存映射上的只读,结果有缓存;调用方放在后台线程。
     */
    fun predictNext(key: String, max: Int): List<String> {
        assocPack?.let { return it.nextChars(key, max) }
        val gp = gramPack ?: return emptyList()
        if (key.isEmpty() || max <= 0) return emptyList()
        synchronized(predictCache) { predictCache[key]?.let { return if (it.size > max) it.subList(0, max) else it } }
        val res = Assoc.nextChars(gp, key, commonChars, PRED_FLOOR, PRED_KEEP)
        synchronized(predictCache) { predictCache[key] = res }
        return if (res.size > max) res.subList(0, max) else res
    }

    // 预测「下一个词」的小缓存(按上屏的词),和 predictCache 一样
    private val predictWordsCache = object : LinkedHashMap<String, List<String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > 64
    }

    /**
     * 联想:key(刚上屏的词)后面最可能接的整个词(2~4 个字),比如「吃」→ 苹果。
     * 先取 predictNext 预测出的前 PRED_WORD_FIRSTS 个字,再在词库里找以它们开头的词,用搭配分排序(见 Assoc.nextWords);
     * 没有搭配模型、没有搭配分时返回空列表。结果有缓存;调用方放在后台线程。
     */
    fun predictWords(key: String, max: Int): List<String> {
        assocPack?.let { return it.nextWords(key, max) }
        val gp = gramPack ?: return emptyList()
        if (key.isEmpty() || max <= 0) return emptyList()
        synchronized(predictWordsCache) { predictWordsCache[key]?.let { return if (it.size > max) it.subList(0, max) else it } }
        val res = Assoc.nextWords(gp, key, predictNext(key, PRED_KEEP), PRED_WORD_FIRSTS, textKeys, textOrder, texts, freqs, PRED_WORD_POOL, PRED_WORD_KEEP)
        synchronized(predictWordsCache) { predictWordsCache[key] = res }
        return if (res.size > max) res.subList(0, max) else res
    }

    /**
     * 笔画组词用:挑「以 firsts 里某个字开头」的词(单字本身不要),accept 通过的才要,score 打分留前 max 个,分数从高到低。
     * 最多看 scanCap 个词。用的是联想那份「按词排序」的下标(用到联想时本来就会建,这里不多占内存)。
     */
    fun pickWords(firsts: List<String>, accept: TextFilter, score: WordScore, max: Int, scanCap: Int): Array<String> =
        StrokeWords.pick(textKeys, textOrder, texts, freqs, firsts, accept, score, max, scanCap)

    /**
     * 长按候选看的读音:词库里文字正好是 text 的条目的拼音(音节之间加空格),多音字最多 max 个、去重。
     * 用的是联想那份「按词排序」的下标(第一次会建,放在后台线程调用)。词库里没有返回空列表。
     */
    fun readings(text: String, max: Int = 4): List<String> {
        val keys = textKeys
        val ord = textOrder
        val out = ArrayList<String>()
        var j = lowerBound(keys, text)
        while (j < keys.size && keys[j] == text && out.size < max) {
            val id = ord[j]
            val c = compactOf[id]
            val sb = StringBuilder()
            var pos = 0
            for (k in sylStart[id] until sylStart[id + 1]) {
                if (sb.isNotEmpty()) sb.append(' ')
                val n = sylLens[k].toInt()
                sb.append(c, pos, pos + n)
                pos += n
            }
            val r = sb.toString()
            if (r !in out) out.add(r)
            j++
        }
        return out
    }

    override fun query(code: String): List<Candidate> {
        val raw = code.lowercase()
        // ü 的别写(jv/yve/lue/nue)统一成词库写法;长度不变。绝大多数输入没有别写,直接走一次查询
        val fixed = Syllabary.normalizeRaw(raw)
        if (fixed == raw) return queryRaw(raw)
        // 有别写:先放按词库写法查到的,再补原样查到的(lue 也可能是 lu + e),按词去重
        val first = queryRaw(fixed)
        val second = queryRaw(raw)
        if (second.isEmpty()) return first
        val seenText = HashSet<String>()
        val merged = ArrayList<Candidate>(first.size + second.size)
        for (c in first) if (seenText.add(c.text)) merged.add(c)
        for (c in second) if (seenText.add(c.text)) merged.add(c)
        val capAll = maxCandidates + PARTIAL_MAX
        return if (merged.size > capAll) merged.subList(0, capAll) else merged
    }

    /**
     * 笔画筛选:只要第一个字符合 accept 的词。和 query 的区别:
     *  - 过滤发生在「挑前 N 个」的时候,所以筛完仍是满额的前 N 个(不是先取前 N 个再筛,那样想要的生僻同音字根本进不了前 N 个);
     *  - 不做整句、混拼、拼错容错(这几样的结果是拼出来的句子,没有"第一个字的笔画"可筛),只查词库、我造的词和最长前缀分段。
     * 只在用户按了「笔筛」并打了笔画时才走这里,平时的查询一点没变。
     */
    fun queryFiltered(code: String, accept: TextFilter): List<Candidate> {
        val raw = code.lowercase()
        val fixed = Syllabary.normalizeRaw(raw)
        val first = queryFilteredRaw(fixed, accept)
        if (fixed == raw) return first
        val second = queryFilteredRaw(raw, accept)
        if (second.isEmpty()) return first
        val seenText = HashSet<String>()
        val merged = ArrayList<Candidate>(first.size + second.size)
        for (c in first) if (seenText.add(c.text)) merged.add(c)
        for (c in second) if (seenText.add(c.text)) merged.add(c)
        val capAll = maxCandidates + PARTIAL_MAX
        return if (merged.size > capAll) merged.subList(0, capAll) else merged
    }

    private fun queryFilteredRaw(raw: String, accept: TextFilter): List<Candidate> {
        val p = raw.replace("'", "")
        if (p.isEmpty()) return emptyList()

        val cuts = ArrayList<Int>()
        var n = 0
        for (ch in raw) {
            if (ch == '\'') {
                if (n > 0 && (cuts.isEmpty() || cuts[cuts.size - 1] != n)) cuts.add(n)
            } else {
                n++
            }
        }

        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()
        val ctx = chain?.ctxRow(prev2, prev)

        fun add(ids: List<Int>, letters: Int, cap: Int) {
            val consumed = rawConsumed(raw, p.length, letters)
            for (id in ids) {
                if (out.size >= cap) return
                if (seen.add(texts[id])) out.add(Candidate(texts[id], consumed))
            }
        }

        val maxC = maxCandidates
        val cutsArr = cuts
        val uw = words?.snapshot()
        val whole = rawConsumed(raw, p.length, p.length)
        if (uw != null) {
            for (t in uw.exact(p)) if (accept.accept(t) && seen.add(t)) out.add(Candidate(t, whole))
        }
        val fi = if (cuts.isEmpty()) fuzzyIndex() else null
        val cn = if (fi != null) Fuzzy.canon(p, fi.mask, Syllabary.segment(p)) else null
        // 我造的词的模糊音(同 queryRaw):折叠视图,不靠大索引
        val fm = if (cuts.isEmpty()) fuzzyMask else 0
        val ucn = if (uw != null && fm != 0) Fuzzy.canon(p, fm, Syllabary.segment(p)) else null
        val uwf = if (ucn != null) uw?.folded(fm) else null
        if (uwf != null && ucn != null) {
            for (t in uwf.exactSkip(ucn.canon, p)) if (accept.accept(t) && seen.add(t)) out.add(Candidate(t, whole))
        }

        val end0 = p + '\u0000'
        val endF = p + '\uffff'
        val fuzzyRoom = if (fi != null && cn != null) maxOf(maxC / 3, 1) else 0   // 给模糊匹配的词留位置(同 queryRaw)
        add(exactTop(p, cutsArr, ctx, accept), p.length, maxC - fuzzyRoom)
        if (fi != null && cn != null) {
            add(top(fi.keys, fi.ids, cn.canon, cn.canon + '\u0000', emptyList(), ctx, p, accept), p.length, maxC)
        }
        if (p.length >= 2) add(top(initialKeys, initialIds, p, end0, emptyList(), ctx, p, accept), p.length, maxC)
        if (uw != null) {
            for (t in uw.prefix(p, USER_WORD_PREFIX)) if (accept.accept(t) && seen.add(t)) out.add(Candidate(t, whole))
            if (uwf != null && ucn != null) {
                for (t in uwf.prefixSkip(ucn.canon, p, USER_WORD_PREFIX)) if (accept.accept(t) && seen.add(t)) out.add(Candidate(t, whole))
            }
        }
        add(top(compactKeys, compactIds, p, endF, cutsArr, ctx, p, accept), p.length, maxC - fuzzyRoom)
        if (p.length >= 2) add(top(initialKeys, initialIds, p, endF, emptyList(), ctx, p, accept), p.length, maxC)
        if (fi != null && cn != null) {
            add(top(fi.keys, fi.ids, cn.canon, cn.canon + '\uffff', emptyList(), ctx, p, accept), p.length, maxC)
        }

        if (cancelled()) return out

        // 分段:找最长的、能精确匹配的前缀(输入了几个音节、想先选第一个字时用)
        var q = p.length - 1
        var added = 0
        while (q >= 1 && added == 0) {
            val sub = p.substring(0, q)
            val subCuts = cuts.filter { it <= q }
            val consumed = rawConsumed(raw, p.length, q)
            for (id in top(compactKeys, compactIds, sub, sub + '\u0000', subCuts, ctx, sub, accept)) {
                if (added >= PARTIAL_MAX) break
                if (seen.add(texts[id])) {
                    out.add(Candidate(texts[id], consumed))
                    added++
                }
            }
            q--
        }
        return out
    }

    /**
     * 相邻键整句容错(0.49.0,37;0.49.1 起只给提示,不动候选):输入本身是合法拼音(nuhao),但某个字母很可能是按到了相邻的键(i 按成 u)。
     * 键盘服务在输入停下来约 0.35 秒以后调用一次(不是每次按键都算,所以平时不增加功耗):
     * 把一个字母换成相邻键、换完仍能切成完整音节的写法逐个打分(词库里的整词或整句,和原写法同一把尺子),
     * 高出门槛才采用。采用了就记进 [typoFix],预览行最左边出现「是不是 nihao」,点一下才换;**不往候选列表里加任何东西,
     * 所以候选的先后、位置都不会因为它变**(以前是插在第二位,后面的候选会往后挪一格,看起来像在跳)。
     * 返回有没有采用(有就让键盘刷新一次提示)。
     * 不做的情况:关着、有分词符或非字母、少于 5 个或多于 20 个字母、最后一个音节还没打完(还在打字)、原写法没法打分。
     * 手指落点偏向(leanHint)印证的写法门槛更低。
     */
    fun nearFix(code: String): Boolean {
        if (!nearKeyOn) return false
        val p = code.lowercase()
        if (p.length < NEAR_MIN || p.length > NEAR_MAX) return false
        for (ch in p) if (ch !in 'a'..'z') return false
        if (Syllabary.segment(p) == null) return false   // 最后一个音节没打完,还在打字:先不试
        val ctx = chain?.ctxRow(prev2, prev)
        val lu = user?.takeIf { it.hasLearned() }
        val uw = words?.snapshot()
        sentence.setGram(gramPack)
        val lh = leanHint
        val leans = if (lh != null && lh.fits(p)) lh.leans else null
        val memo = HashMap<String, Double>()
        fun best(v: String): Double {
            val old = memo[v]
            if (old != null) return old
            var b = Double.NaN
            val ids = top(compactKeys, compactIds, v, v + '\u0000', emptyList(), ctx, v)
            if (ids.isNotEmpty()) b = sentence.exactScore(ids[0], lu, ctx, prev)
            if (v.length >= SENTENCE_MIN && !cancelled()) {
                val s = sentence.decodeTop(v, null, lu, ctx, 1, uw, chain, prev).firstOrNull()
                if (s != null && s.letters == v.length && (b.isNaN() || s.score > b)) b = s.score
            }
            memo[v] = b
            return b
        }
        nearRuns++
        val scorer = object : NearKeyFix.Scorer {
            override fun score(variant: String): Double {
                nearScored++
                return best(variant)
            }

            // 粗分:只查词库里有没有这个整词(一次二分,不解码整句),给写法排先后用
            override fun quick(variant: String): Double {
                val ids = top(compactKeys, compactIds, variant, variant + '\u0000', emptyList(), ctx, variant)
                return if (ids.isEmpty()) Double.NaN else sentence.exactScore(ids[0], lu, ctx, prev)
            }
        }
        val pick = NearKeyFix.choose(
            p, leans, scorer, NEAR_TRIES, NEAR_MARGIN, NEAR_MARGIN_LEAN,
            { cancelled() },
        ) ?: return false
        nearHits++
        if (pick.leaned) nearLeanHits++
        typoFix = Pair(p, pick.variant)   // 预览行给「是不是 xxx」;点了才换,不动候选
        return true
    }

    private fun queryRaw(raw: String): List<Candidate> {
        val p = raw.replace("'", "")
        if (p.isEmpty()) return emptyList()

        // 用户标出的音节边界(用 p 中的字符偏移表示)
        val cuts = ArrayList<Int>()
        var n = 0
        for (ch in raw) {
            if (ch == '\'') {
                if (n > 0 && (cuts.isEmpty() || cuts[cuts.size - 1] != n)) cuts.add(n)
            } else {
                n++
            }
        }

        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()
        // 我常在上一个词后面接的词:给这些候选加分(只在有记录时才查)
        val ctx = chain?.ctxRow(prev2, prev)

        fun add(ids: List<Int>, letters: Int, cap: Int) {
            val consumed = rawConsumed(raw, p.length, letters)
            for (id in ids) {
                if (out.size >= cap) return
                if (seen.add(texts[id])) out.add(Candidate(texts[id], consumed))
            }
        }

        val maxC = maxCandidates   // 这次查询用的候选上限(设置页可调)
        val lu = user?.takeIf { it.hasLearned() }
        val cutsArr = cuts.toIntArray()
        // 我自己造的词:整串正好是我的词时排在所有候选最前面
        val uw = words?.snapshot()
        if (uw != null) {
            val whole = rawConsumed(raw, p.length, p.length)
            for (t in uw.exact(p)) if (seen.add(t)) out.add(Candidate(t, whole))
        }
        // 模糊音:有分词符时不用(用户已经手动分好了);索引没建好时这一次先不用
        val fi = if (cuts.isEmpty()) fuzzyIndex() else null
        val seg: IntArray? by lazy { Syllabary.segment(p) }   // 音节切分最多算一次(模糊音、混拼都要用)
        val cn = if (fi != null) Fuzzy.canon(p, fi.mask, seg) else null
        // 我造的词的模糊音:不靠大索引(只有几千个词,按需折叠一份),所以索引还在建时也能用
        val fm = if (cuts.isEmpty()) fuzzyMask else 0
        val ucn = if (uw != null && fm != 0) Fuzzy.canon(p, fm, seg) else null
        val uwf = if (ucn != null) uw?.folded(fm) else null
        if (uwf != null && ucn != null) {
            val whole = rawConsumed(raw, p.length, p.length)
            for (t in uwf.exactSkip(ucn.canon, p)) if (seen.add(t)) out.add(Candidate(t, whole))
        }
        val end0 = p + '\u0000'
        val endF = p + '\uffff'
        // 开着模糊音时给模糊匹配的词留位置:常见音节(zi / si …)精确匹配的词就能塞满候选上限,不留的话模糊的词永远排不进来
        val fuzzyRoom = if (fi != null && cn != null) maxOf(maxC / 3, 1) else 0
        add(exactTop(p, cuts, ctx, null), p.length, maxC - fuzzyRoom)
        val hadExact = out.isNotEmpty()   // 整串正好是词库里的一个词
        if (fi != null && cn != null) {
            add(top(fi.keys, fi.ids, cn.canon, cn.canon + '\u0000', emptyList(), ctx, p), p.length, maxC)
        }
        if (p.length >= 2) add(top(initialKeys, initialIds, p, end0, emptyList(), ctx), p.length, maxC)
        if (uw != null) {
            // 我造的词里以打出来的开头的(补全),排在词库的补全前面
            val whole = rawConsumed(raw, p.length, p.length)
            for (t in uw.prefix(p, USER_WORD_PREFIX)) if (seen.add(t)) out.add(Candidate(t, whole))
            if (uwf != null && ucn != null) {
                for (t in uwf.prefixSkip(ucn.canon, p, USER_WORD_PREFIX)) if (seen.add(t)) out.add(Candidate(t, whole))
            }
        }
        add(top(compactKeys, compactIds, p, endF, cuts, ctx), p.length, maxC - fuzzyRoom)
        if (p.length >= 2) add(top(initialKeys, initialIds, p, endF, emptyList(), ctx), p.length, maxC)
        if (fi != null && cn != null) {
            add(top(fi.keys, fi.ids, cn.canon, cn.canon + '\uffff', emptyList(), ctx, p), p.length, maxC)
        }

        // 整句:把拼音切成几个词拼成整句(最多 3 句,歧义切分各给一句;模糊音下再加最多 2 句)。
        // 整串不是一个词时放在最前面;整串本来就是词时(输入够长才查)放在这些词后面,只给 2 句
        var sentenceDone = false
        sentence.setGram(gramPack)
        val sents = ArrayList<SentenceDecoder.Result>()
        if (p.length >= SENTENCE_MIN && (!hadExact || p.length >= SENTENCE_MIN_EXACT) && !cancelled()) {
            // 相邻的词用我的「词接词」记录加分
            sents.addAll(sentence.decodeTop(p, cutsArr, lu, ctx, SENTENCE_K, uw, chain, prev))
        }
        val nExactSents = sents.size
        if (fi != null && cn != null && p.length >= SENTENCE_MIN && !cancelled()) {
            sents.addAll(sentence.decodeFuzzyTop(p, cn, fi.keys, fi.ids, lu, ctx, 2, chain, uw?.folded(fi.mask), prev))
        }
        if (sents.size > nExactSents && nExactSents > 0) {
            // 模糊音整句和精确整句按分数一起排(同分时精确的在前:排序是稳定的)。模糊整句里写错的词已经逐个扣过分了,
            // 这里不再整体扣。以前模糊的永远排在精确的后面,打 sang 想要「今天晚上」却先给「今天晚丧」
            sents.sortByDescending { it.score }
        }
        if (sents.isNotEmpty()) {
            val limit = if (hadExact) SENT_WITH_EXACT else SENT_SHOWN
            // 整串本来就是词时,整句固定放在第 4 位(0.49.2 起;以前是「精确匹配词的个数」和 3 里较小的,个数一变位置就变);不够 4 个就放最后。整串不是词时整句放最前
            var at = if (hadExact) minOf(SENT_AT, out.size) else 0
            var shown = 0
            val done = HashSet<String>()
            for (s in sents) {
                if (shown >= limit) break
                if (!done.add(s.text)) continue
                if (!seen.add(s.text)) {
                    if (hadExact) continue
                    out.removeAll { it.text == s.text }   // 原来排在后面的同一句,提到前面来
                    if (at > out.size) at = out.size
                }
                out.add(at++, Candidate(s.text, rawConsumed(raw, p.length, s.letters)))
                shown++
            }
            if (shown > 0) {
                lastSentences = sents
                lastSentenceP = p
                sentenceDone = true
            }
        }
        // 混拼:输入里有没法当成完整音节的字母(zgren、wmmtquks),每个音节可以只写声母,最后一个音节可以没打完。
        // 能切成完整音节的输入(绝大多数)不会走到这里
        if (!sentenceDone && p.length >= MIXED_MIN && seg == null && !cancelled()) {
            val m = sentence.decodeMixed(p, cutsArr, lu, ctx)
            if (m != null) {
                val consumed = rawConsumed(raw, p.length, m.letters)
                out.removeAll { it.text == m.text }
                out.add(0, Candidate(m.text, consumed))
                seen.add(m.text)
                var at = 1
                for (alt in m.alternatives) {
                    if (seen.add(alt)) out.add(at++, Candidate(alt, consumed))
                }
                lastSentences = listOf(m)
                lastSentenceP = p
            }
        }

        // 拼错容错:只有上面所有办法都解释不了整串(没有任何候选能吃完整串)时才试,平时一点开销都没有。
        // 只在出错位置附近改一处(写反 / 按错相邻键 / 多打 / 漏打),改完是合法拼音才查词;
        // 查到的放在最前面(此时 out 是空的),空格直接上屏改正后的词。有分词符的输入不改
        if (cuts.isEmpty() && p.length >= TYPO_MIN && out.none { it.consumed >= raw.length } && !cancelled()) {
            var found = 0
            var sentTried = 0
            val whole = rawConsumed(raw, p.length, p.length)
            var fixV: String? = null
            val lh = leanHint
            val leans = if (lh != null && lh.fits(p)) lh.leans else null   // 手指落点偏向:偏向的相邻键先试
            for (v in Typo.variants(p, TYPO_VARIANTS, leans)) {
                if (found >= TYPO_MAX) break
                // 学习记录按用户实际打的(带错的)写法记,所以下次同样打错也排在前面
                val ids = top(compactKeys, compactIds, v, v + '\u0000', emptyList(), ctx, p)
                for (id in ids) {
                    if (found >= TYPO_MAX) break
                    if (seen.add(texts[id])) {
                        out.add(Candidate(texts[id], whole))
                        if (fixV == null) fixV = v
                        found++
                    }
                }
                // 整串不是一个词:改完后拼整句(最多试几个写法,整句比查词贵)
                if (ids.isEmpty() && p.length >= SENTENCE_MIN && sentTried < TYPO_SENT && !cancelled()) {
                    sentTried++
                    val s = sentence.decode(v, null, lu, ctx)
                    if (s != null && s.letters == v.length && seen.add(s.text)) {
                        out.add(Candidate(s.text, whole))
                        if (fixV == null) fixV = v
                        found++
                    }
                }
            }
            // 给键盘的「是不是 xxx」提示:先在词库里找整体最接近的词(可以改好几处,按输入长度放宽,
            // 写反 / 按错相邻键比多打漏打更像手滑);找不到再用上面改一处查到的写法
            var fixKey: String? = null
            if (!cancelled()) {
                val k = minOf(FUZZ_MAX_EDITS, maxOf(1, p.length / 3))
                if (p.length <= FUZZ_MAX_LEN) fixKey = FuzzyKey.find(p, compactKeys, compactIds, freqs, k * 3) { cancelled() }
                // 整串对不上哪个词(一句话、好几处错):整串切成音节,每个音节允许几处错,结果一定是合法拼音。
                // 改出来的拼音必须真能查到词 / 拼成整句才用(查到的放在候选最前面),不然不提示
                if (fixKey == null && !cancelled()) {
                    val rv = SyllableFix.repair(p, k * 3) { cancelled() }
                    if (rv != null && rv != p) {
                        val w = ArrayList<Candidate>()
                        for (id in top(compactKeys, compactIds, rv, rv + '\u0000', emptyList(), ctx, p)) {
                            if (w.size >= TYPO_MAX) break
                            if (seen.add(texts[id])) w.add(Candidate(texts[id], whole))
                        }
                        if (w.isEmpty() && rv.length >= SENTENCE_MIN && !cancelled()) {
                            val s = sentence.decode(rv, null, lu, ctx)
                            if (s != null && s.letters == rv.length && seen.add(s.text)) w.add(Candidate(s.text, whole))
                        }
                        if (w.isNotEmpty()) {
                            out.addAll(0, w)
                            fixKey = rv
                        }
                    }
                }
            }
            if (fixKey == null) fixKey = fixV
            if (fixKey != null) typoFix = Pair(raw, fixKey)
        }

        if (cancelled()) return out   // 已经有更新的按键:这次的结果会被丢掉,后面的分段不用做了

        // 分段:找最长的、能精确匹配的前缀
        var q = p.length - 1
        var added = 0
        while (q >= 1 && added == 0) {
            val sub = p.substring(0, q)
            val subCuts = cuts.filter { it <= q }
            val consumed = rawConsumed(raw, p.length, q)
            for (id in top(compactKeys, compactIds, sub, sub + '\u0000', subCuts, ctx)) {
                if (added >= PARTIAL_MAX) break
                if (seen.add(texts[id])) {
                    out.add(Candidate(texts[id], consumed))
                    added++
                }
            }
            q--
        }
        return out
    }

    /**
     * 当前输入的上文(中文):优先用 prev2 + prev(本输入法刚上屏的词,包括这一段里已经选好、还没上屏的);
     * 光标前读到的更长、并且正好以它们结尾时用光标前的(多出几个字,三字搭配才查得到);
     * 没有 prev 时(新输入框、挪过光标、别的方式输入过)用光标前读到的。都没有返回 ""。
     */
    private fun contextText(): String {
        val pv = prev
        val c = cursorCtx
        if (pv == null) return c ?: ""
        val p2 = prev2
        val base = if (p2 != null) p2 + pv else pv
        return if (c != null && c.length > base.length && c.endsWith(base)) c else base
    }

    /**
     * 整串精确匹配的词。有上文并且装了搭配模型时,多挑一些(CTX_POOL 个)再按上文重排;
     * 否则和直接调 top 完全一样(不多做任何事)。
     */
    private fun exactTop(p: String, cuts: List<Int>, ctx: Map<String, Long>?, accept: TextFilter?): List<Int> {
        val end0 = p + '\u0000'
        if (gramPack == null) return top(compactKeys, compactIds, p, end0, cuts, ctx, p, accept)
        val ct = contextText()
        if (ct.isEmpty()) return top(compactKeys, compactIds, p, end0, cuts, ctx, p, accept)
        val ids = top(compactKeys, compactIds, p, end0, cuts, ctx, p, accept, maxOf(maxCandidates, CTX_POOL))
        return rerankByContext(ids, ct, p, ctx)
    }

    /**
     * 同一串拼音的几个词按上文重排:我选过的(含我常接在上一个词后面的)原样排最前,其余的按
     * 「对数词频 + 搭配分」从高到低(分数和整句里每个词的分数同一把尺子,见 SentenceDecoder.ctxWordScore);
     * 分数相同的保持原来的词频顺序。ids 已经是 top 排好的顺序。
     */
    private fun rerankByContext(ids: List<Int>, ct: String, code: String, ctx: Map<String, Long>?): List<Int> {
        if (ids.size < 2) return ids
        val u = user?.takeIf { it.hasLearned() }
        val boosted = u != null || ctx != null
        val win = u?.recent(code)
        val mine = ArrayList<Int>()
        val rest = ArrayList<Int>()
        for (id in ids) {
            val learned = boosted && UserFreq.rank(u, code, texts[id], win, ctx?.get(texts[id]) ?: 0L) != 0L
            if (learned) mine.add(id) else rest.add(id)
        }
        if (rest.size < 2) return ids
        val sd = sentence
        val tail3 = if (ct.length >= GramPack.CTX_CHARS) ct.substring(ct.length - GramPack.CTX_CHARS) else null
        val scored = rest.map { Pair(it, sd.ctxWordScore(it, ct, tail3)) }.sortedByDescending { it.second }
        val out = ArrayList<Int>(ids.size)
        out.addAll(mine)
        for (s in scored) out.add(s.first)
        return out
    }

    /**
     * 只挑出最靠前的 MAX 个(我选过的优先,其余按词频),用一个小的有序数组,不对整个区间排序。
     * 输入 a、zh 这种很短的前缀时,匹配的条目可能有几万条,全排序很费 CPU。
     */
    private fun top(
        keys: Array<String>, ids: IntArray, from: String, to: String, cuts: List<Int>,
        ctx: Map<String, Long>? = null,
        code: String = from,   // 查学习记录用的编码;模糊音查规范形索引时 from 是折叠后的,code 是用户实际打的
        accept: TextFilter? = null,   // 笔画筛选:不要的词在挑选时就不进候选池,这样筛出来的仍是满额的前几名(不是先取前 30 再筛)
        cap: Int = maxCandidates,     // 最多挑几个;按上文重排时要多挑一些(见 exactTop)
    ): List<Int> {
        val lo = lowerBound(keys, from)
        val hi = lowerBound(keys, to)
        if (hi <= lo) return emptyList()
        val u = user?.takeIf { it.hasLearned() }   // 没学过任何词就完全不查表
        val boosted = u != null || ctx != null
        val win = u?.recent(code)   // 这个编码最近几次的选择,整次查询取一次
        val maxC = cap
        val bestId = IntArray(maxC)
        val bestKey = LongArray(maxC)
        var size = 0
        for (j in lo until hi) {
            val id = ids[j]
            if (cuts.isNotEmpty() && !boundariesOk(id, cuts)) continue
            // 我选过的排在没选过的前面,最近选的最靠前(同音高频字再看最近几次里出现几次,见 UserFreq.rank);
            // 没有任何学习记录的词按词频。没有学习记录时,顺序和纯词频完全一样
            val key = if (!boosted) {
                freqs[id].toLong()
            } else {
                val r = UserFreq.rank(u, code, texts[id], win, ctx?.get(texts[id]) ?: 0L)
                if (r != 0L) r else freqs[id].toLong()
            }
            if (size == maxC && key <= bestKey[maxC - 1]) continue
            if (accept != null && !accept.accept(texts[id])) continue   // 先比分数再问过滤:池子满了以后大部分词连问都不用问
            if (!GlyphFilter.accepts(texts[id])) continue   // 系统字体没有字形的字不占名额(显示出来只是方框),后面有字形的才补得上来
            var pos = if (size < maxC) size else maxC - 1
            while (pos > 0 && bestKey[pos - 1] < key) {
                bestKey[pos] = bestKey[pos - 1]
                bestId[pos] = bestId[pos - 1]
                pos--
            }
            bestKey[pos] = key
            bestId[pos] = id
            if (size < maxC) size++
        }
        val out = ArrayList<Int>(size)
        for (k in 0 until size) out.add(bestId[k])
        return out
    }

    override fun learn(code: String, text: String) {
        // 和查询用同一种写法记,下次查才对得上(jv 记成 ju)
        val c = Syllabary.normalize(code)
        val sp = lastSentenceP
        if (sp != null) {
            for (s in lastSentences) {
                if (s.text == text && s.letters <= sp.length && c == sp.substring(0, s.letters)) {
                    // 选的是整句:句子里每个词各记一笔(整句本身不在词库里,记不了)
                    for (k in s.words.indices) user?.learn(s.codes[k], s.words[k])
                    return
                }
            }
        }
        user?.learn(c, text)
    }

    /** cuts(升序)里的每个位置,都必须恰好是该词条的一个音节结束处。 */
    private fun boundariesOk(id: Int, cuts: List<Int>): Boolean {
        var count = 0
        var ci = 0
        for (k in sylStart[id] until sylStart[id + 1]) {
            count += sylLens[k].toInt()
            if (ci < cuts.size && cuts[ci] < count) return false
            if (ci < cuts.size && cuts[ci] == count) ci++
        }
        return ci >= cuts.size
    }

    private companion object {
        const val MAX = 30   // 候选上限的默认值
        const val MIN_CANDIDATES = 10
        const val MAX_CANDIDATES = 100
        const val CTX_POOL = 60   // 按上文重排时,整串精确匹配的词先挑多少个进池子(同音字几百个,常用的前 60 个够了;显示的数量仍受候选上限限制)
        const val PARTIAL_MAX = 8
        const val SENTENCE_MIN = 5   // 少于这么多字母不拼整句
        const val SENTENCE_MIN_EXACT = 6   // 整串本来就是词库里的词时,至少这么长才再查整句(给歧义切分)
        const val SENTENCE_K = 3     // 整句最多几种切法
        const val USER_WORD_PREFIX = 3   // 我造的词里,补全最多放几个
        const val TYPO_MIN = 3       // 少于这么多字母不做拼错容错(太短改什么都对得上)
        const val TYPO_VARIANTS = 8  // 最多试几个改过的写法
        const val TYPO_MAX = 6       // 容错最多给几个候选
        const val FUZZ_MAX_LEN = 16  // 提示用的多处容错(按词找):输入超过这么多字母不按词找,只按整句改(SyllableFix 最多 24 个)
        const val FUZZ_MAX_EDITS = 5 // 提示用的多处容错:最多改几处(实际按长度放宽,每 3 个字母 1 处)
        const val TYPO_SENT = 3      // 最多对几个改过的写法拼整句
        const val NEAR_MIN = 5       // 相邻键整句容错:少于这么多字母不试
        const val NEAR_MAX = 20      // 多于这么多字母不试(整句解码的成本随长度涨)
        const val NEAR_TRIES = 6     // 最多给几个写法打分(外加原写法一次)
        const val NEAR_MARGIN = 5.0  // 换了以后要比原写法高出多少分才采用(对数概率,5.0 约 150 倍);没有实测,第一次用先偏保守。整句里「两个词并成一个词」天然占便宜,所以门槛不能低
        const val NEAR_MARGIN_LEAN = 3.0   // 手指落点确实偏向这个键时的门槛
        const val SENT_SHOWN = 4     // 整句最多放几个到候选里(含模糊音的)
        const val SENT_WITH_EXACT = 2   // 整串本来就是词时,整句最多放几个
        const val SENT_AT = 3           // 整串本来就是词时,整句放在第几位(从 0 数,3 = 第 4 位)
        const val MIXED_MIN = 4      // 少于这么多字母不查混拼(2、3 个字母的纯声母原来就能查)
        const val MINE_FLOOR = 1L shl 45   // 联想排序键 >= 这个的是我打过的词(见 UserFreq 的分层)
        const val FREQ_WEIGHT = 4.0        // 联想排序里词频(取对数后归一到 0~1)占多少分,搭配分满分约 17
        const val PRED_CHARS = 1500        // 「下一个字」预测只在最常用的这些字里挑
        const val PRED_KEEP = 8            // 每个词最多缓存几个预测
        const val PRED_FLOOR = 80          // 搭配字节值要超过它才算(= GramPack 的 SCORE_FLOOR × 10,低于它的搭配分是 0)
        const val PRED_WORD_FIRSTS = 4     // 「下一个词」只在预测出的前几个字里展开
        const val PRED_WORD_POOL = 48      // 每个字只看词频前这么多个以它开头的词
        const val PRED_WORD_KEEP = 6       // 每个词最多缓存几个预测的词
    }
}

/** 长按候选看的笔画信息:count = 笔画数,order = 单字的笔顺(词没有)。 */
class StrokeInfo(val count: Int, val order: String?)

/** 笔画引擎:输入 h/s/p/n/z 序列,前缀匹配;* 代表任意一笔;精确匹配的排前面。整字(queryExact)只要笔画数刚好的。 */
class StrokeEngine(
    internal val texts: Array<String>,
    internal val codeOf: Array<String>,
    internal val freqs: IntArray,
    private val user: UserFreq? = null,
    order: IntArray? = null,   // 已经排好的顺序(来自二进制缓存)
    internal val tfreqs: IntArray? = null,   // 繁体字频(笔画词库第 4 列);旧词库没有这一列 = null
) : Engine {

    /** 笔画页字形偏好:false = 简体优先(默认),true = 繁体优先。键盘服务按设置页设,每次弹出键盘更新一次。见 StrokeRank。 */
    @Volatile var tradFirst: Boolean = false

    private val keys: Array<String>
    internal val ids: IntArray

    init {
        val s = order ?: IdxSort.by(texts.size) { codeOf[it] }
        ids = s
        keys = Array(s.size) { codeOf[s[it]] }
    }

    /** 拼音里的「笔画筛选」用:字 → 笔画的反查索引。第一次要用时才建(在后台查询线程里),随这个引擎一起释放;不用笔画筛选就不占。 */
    @Volatile private var charIdx: StrokeIndex? = null
    private val charIndex: StrokeIndex
        get() = charIdx ?: synchronized(this) { charIdx ?: StrokeIndex(texts, codeOf).also { charIdx = it } }

    /** 反查索引建好了没有(长按候选看笔画数时,没建好就放到后台线程去建,不卡界面)。 */
    fun indexReady(): Boolean = charIdx != null

    /** 提前把反查索引建好(在后台线程调用,用户按了「笔筛」之后),第一次筛选就不用等。 */
    fun prepareFilter() {
        charIndex.size()
    }

    /** 过滤条件:候选词的第一个字,有一种笔顺是以 strokes(h s p n z 组成的串)开头的才要。 */
    fun firstStrokes(strokes: String): TextFilter {
        val ix = charIndex
        return object : TextFilter {
            override fun accept(text: String): Boolean = ix.hasPrefix(text, strokes)
        }
    }

    override fun query(code: String): List<Candidate> = search(code, false, null)

    /**
     * 后台查询线程用:cancel() 为 true(已经有更新的按键)就中途放弃、返回空列表,这次的结果反正会被丢掉。
     * 取消函数是参数传进来的,不存在引擎里:主线程上同步查一次(按空格时候选还没回来)不会误用到旧查询留下的「已过期」标记。
     */
    fun queryCancellable(code: String, cancel: () -> Boolean): List<Candidate> = search(code, false, cancel)

    /**
     * 整字:只要笔画数刚好等于输入的字(* 代表任意一笔,所以 h***** 就是「横开头、一共 6 画」)。
     * 不带 * 时编码必须正好等于输入,只是一小段连续区间,比前缀查询还快。
     */
    fun queryExact(code: String, cancel: (() -> Boolean)? = null): List<Candidate> = search(code, true, cancel)

    private fun search(code: String, exact: Boolean, cancel: (() -> Boolean)?): List<Candidate> {
        if (code.isEmpty()) return emptyList()
        val star = code.indexOf('*')
        val prefix = if (star < 0) code else code.substring(0, star)
        val u = user?.takeIf { it.hasLearned() }

        // 只挑最靠前的 SLOTS 个。排序分档见 StrokeRank.finalKey:
        //   我在这串笔画下亲手选过的 > 笔画正好写完的字里选过的 > 笔画正好写完的常用字 >
        //   还没写完的字里选过的(前缀带过来的) > 其余(偏好字形的常用字 > 另一种字形的常用字 > 没字频的生僻字;
        //   同一档里笔画数刚好等于输入的 > 还没打完的;再按字频(2 倍一档);精确字频;笔画短的)
        val bestId = IntArray(SLOTS)
        val bestKey = LongArray(SLOTS)
        var size = 0
        val win = u?.recent(code)   // 这个输入最近几次的选择,整次查询取一次
        val tfq = tfreqs
        val trad = tradFirst
        fun offer(id: Int) {
            val len = codeOf[id].length
            val r = if (u != null) UserFreq.rank(u, code, texts[id], win, 0L) else 0L
            // 笔画数刚好等于输入的(用户已经打完了整个字)排在还没打完的前面,再按字频。
            // 以前字频排在"笔画数刚好"前面:前缀(如撇折点)后面接着的常用字有几百个,只留前 80 个,
            // 刚好 3 笔的字(么)字频不够高就被挤出去了,往后翻也没有
            val key = StrokeRank.finalKey(r, freqs[id], if (tfq != null) tfq[id] else 0, trad, len == code.length, len)
            if (size == SLOTS && key <= bestKey[SLOTS - 1]) return
            if (!GlyphFilter.accepts(texts[id])) return   // 系统字体没有字形的字不占名额,后面有字形的才补得上来
            var pos = if (size < SLOTS) size else SLOTS - 1
            while (pos > 0 && bestKey[pos - 1] < key) {
                bestKey[pos] = bestKey[pos - 1]
                bestId[pos] = bestId[pos - 1]
                pos--
            }
            bestKey[pos] = key
            bestId[pos] = id
            if (size < SLOTS) size++
        }

        // 前缀很短(一两笔)时要扫几万条:每 4096 条问一次「有没有更新的按键」,有就不扫了(结果会被丢掉)
        if (prefix.isEmpty()) {
            for (j in ids.indices) {
                if (cancel != null && (j and SCAN_CHECK) == SCAN_CHECK && cancel()) return emptyList()
                if (matches(ids[j], code, exact)) offer(ids[j])
            }
        } else {
            val lo = lowerBound(keys, prefix)
            val hi = lowerBound(keys, if (exact && star < 0) prefix + '\u0000' else prefix + '\uffff')
            for (j in lo until hi) {
                if (cancel != null && ((j - lo) and SCAN_CHECK) == SCAN_CHECK && cancel()) return emptyList()
                val id = ids[j]
                if ((star < 0 && !exact) || matches(id, code, exact)) offer(id)
            }
        }
        if (size == 0) return emptyList()

        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()
        for (k in 0 until size) {
            if (out.size >= MAX) break
            val id = bestId[k]
            // 兼容区的同形字(看起来一模一样、编码不同)按规范化后的字去重
            if (seen.add(java.text.Normalizer.normalize(texts[id], java.text.Normalizer.Form.NFKC))) {
                out.add(Candidate(texts[id], code.length))
            }
        }
        return out
    }

    /**
     * 笔画组词:code 里用 ' 隔开每个字的笔画,如 hs'sphn(第一个字打 hs,第二个字打 sphn)。
     * 先照常查第一段的首字候选(最多 40 个),再在词库里挑「以这些字开头、后面每个字的笔画都对得上」的词
     * (见 StrokeWords,总共最多看 WORD_SCAN_CAP 个词);词比单字靠前:我选过的最前,其余字数刚好等于段数的优先,再按词频。
     * 最后跟几个「只上屏第一个字」的候选(消耗第一段和分字符),剩下的笔画留在组合区继续打,和拼音的分段上屏一样。
     * 拼音词库(dict)还没加载好时只有这几个单字候选;加载完服务会再查一次。
     * 尾巴是空段(hs')表示第二个字任意,只要是两个字以上、第一个字对得上的词。
     */
    fun queryWords(code: String, dict: PinyinEngine?, exact: Boolean = false, cancel: (() -> Boolean)? = null): List<Candidate> {
        val segs = code.split('\'')
        val first = segs[0]
        if (first.isEmpty()) return emptyList()
        val chars = search(first, exact, cancel)   // 整字开着时,每一段都要笔画数刚好
        if (chars.isEmpty()) return emptyList()
        if (cancel != null && cancel()) return emptyList()   // 取词前再问一次:取词要扫词库,有更新的按键就不做了
        val out = ArrayList<Candidate>()
        if (dict != null) {
            val u = user?.takeIf { it.hasLearned() }
            val plain = code.replace("'", "")   // 学习记录里用的编码:各段连起来,和单字一样不带分字符
            val win = u?.recent(plain)
            val n = segs.size
            val score = WordScore { text, freq ->
                val mine = if (u != null) UserFreq.rank(u, plain, text, win, 0L) else 0L
                if (mine != 0L) {
                    (1L shl 62) or mine
                } else {
                    val exact = if (text.codePointCount(0, text.length) == n) (1L shl 40) else 0L
                    exact or freq.toLong()
                }
            }
            val firsts = ArrayList<String>(chars.size)
            for (c in chars) firsts.add(c.text)
            val words = run {
                val base = StrokeWords.accept(charIndex, segs.toTypedArray(), exact)
                dict.pickWords(
                    firsts,
                    object : TextFilter { override fun accept(text: String): Boolean = base.accept(text) && GlyphFilter.accepts(text) },
                    score, WORD_MAX, WORD_SCAN_CAP,
                )
            }
            for (t in words) out.add(Candidate(t, code.length))
        }
        val consumed = first.length + 1
        var added = 0
        for (c in chars) {
            if (added >= WORD_PARTIAL) break
            out.add(Candidate(c.text, consumed))
            added++
        }
        return out
    }

    /**
     * 长按候选看的笔画信息:笔画数(词是各字之和,都取第一种笔顺)、单字的笔顺(用 一丨丿丶ㄥ 画出来)。
     * 笔画表里没有就返回 null。第一次会建反查索引,放在后台线程调用。
     */
    fun infoOf(text: String): StrokeInfo? {
        val ix = charIndex
        val n = ix.strokeCount(text)
        if (n < 0) return null
        var order: String? = null
        if (text.codePointCount(0, text.length) == 1) {
            val c = ix.firstCode(text.codePointAt(0))
            if (c != null) {
                val sb = StringBuilder(c.length)
                for (ch in c) {
                    sb.append(
                        when (ch) {
                            'h' -> '一'
                            's' -> '丨'
                            'p' -> '丿'
                            'n' -> '丶'
                            else -> 'ㄥ'
                        },
                    )
                }
                order = sb.toString()
            }
        }
        return StrokeInfo(n, order)
    }

    override fun learn(code: String, text: String) {
        // 单字且是纯笔画:已打出的每个前缀都记一笔(从两笔起),打到几笔选它都算「在这串笔画下选过」。
        // 词、带 * 的输入保持原样只记这一串。只在选字时跑一次,查询不受影响
        if (user != null && text.codePointCount(0, text.length) == 1 && isPlainStrokes(code)) {
            user.learnPrefixes(code, text, 2)
        } else {
            user?.learn(code, text)
        }
    }

    private fun isPlainStrokes(code: String): Boolean {
        for (ch in code) if (ch != 'h' && ch != 's' && ch != 'p' && ch != 'n' && ch != 'z') return false
        return code.isNotEmpty()
    }

    private fun matches(id: Int, code: String, exact: Boolean = false): Boolean {
        val c = codeOf[id]
        if (if (exact) c.length != code.length else c.length < code.length) return false
        for (i in code.indices) {
            if (code[i] != '*' && code[i] != c[i]) return false
        }
        return true
    }

    private companion object {
        const val MAX = 40
        const val SLOTS = 80   // 同一个字可能有几种笔顺,多取一些再去重
        const val SCAN_CHECK = 4095   // 扫描里每 4096 条检查一次「是否已过期」(掩码)
        const val WORD_MAX = 30         // 笔画组词最多给几个词
        const val WORD_SCAN_CAP = 8000  // 一次最多看几个词(常用字开头的词有几千个,扫描量有上限,手机上一次按键约十几毫秒)
        const val WORD_PARTIAL = 8      // 后面跟几个「只上屏第一个字」的候选
    }
}

/**
 * 词库格式(UTF-8,Tab 分隔,# 开头为注释):
 *   pinyin.txt:  词 <Tab> pin yin <Tab> 词频(可省略)
 *   stroke.txt:  字 <Tab> hspnz 笔画串 <Tab> 简体字频(可省略) <Tab> 繁体字频(可省略)
 *   english.txt: 词 <Tab> 权重
 *   english_bigram.txt: 前词 <Tab> 后词 <Tab> 权重
 * 前两个和 Rime 的 .dict.yaml 正文列顺序一致。
 * 优先读 DictStore 文件夹里的词库(词库管理下载的,或手动放进去的);没有就用 assets 里的内置小样本。
 */
object DictLoader {

    private fun openDict(context: Context, name: String): java.io.InputStream {
        val f = DictStore.file(context, name)
        return if (f.isFile && f.length() > 0) f.inputStream() else context.assets.open(name)
    }

    /** 词库文件夹里的文件(有才返回);没有就是用 assets 样本,不做缓存。 */
    private fun userFile(context: Context, name: String): java.io.File? {
        val f = DictStore.file(context, name)
        return if (f.isFile && f.length() > 0) f else null
    }

    /** 拼音引擎;装了搭配模型(gram.bin)就一并挂上,整句转换会用到。 */
    fun loadPinyin(context: Context): Engine? {
        val e = loadPinyinCore(context)
        (e as? PinyinEngine)?.let { pe ->
            pe.gramPack = loadGram(context)
            pe.assocPack = loadAssoc(context)
            val src = userFile(context, DictStore.PINYIN_FILE)
            if (src != null) {
                val app = context.applicationContext
                pe.orderCache = object : OrderCache {
                    override fun load(name: String, n: Int): IntArray? = DictCache.loadOrder(app, name, src, n)
                    override fun save(name: String, order: IntArray) = DictCache.saveOrder(app, name, src, order)
                }
            }
        }
        return e
    }

    // assets 里的联想小表(约 5 MB)进程里只读一次,换引擎(改设置、换词库)时沿用
    @Volatile private var assocCache: AssocPack? = null

    private fun loadAssoc(context: Context): AssocPack? {
        assocCache?.let { return it }
        return try {
            ErrorHint.clear("assoc")
            val bytes = context.assets.open("assoc.bin").use { it.readBytes() }
            AssocPack.open(bytes).also { assocCache = it }
        } catch (e: Throwable) {
            AppLog.w(TAG, "load assoc failed", e)
            ErrorHint.set("assoc", ErrorHint.of("联想数据加载失败(联想只用词库补全)", e))
            null
        }
    }

    // 文件没变(路径 + 大小 + 修改时间)就沿用上次映射好的,不重复映射
    @Volatile private var gramCache: Pair<String, GramPack>? = null

    private fun loadGram(context: Context): GramPack? = try {
        val f = userFile(context, DictStore.GRAM_FILE)
        ErrorHint.clear("gram")
        if (f == null) {
            gramCache = null
            null
        } else {
            val stamp = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
            val c = gramCache
            if (c != null && c.first == stamp) {
                c.second
            } else {
                GramPack.open(f).also { gramCache = stamp to it }
            }
        }
    } catch (e: Throwable) {
        AppLog.w(TAG, "load gram failed", e)
        ErrorHint.set("gram", ErrorHint.of("搭配模型加载失败(整句只按词频选词)", e))
        null
    }

    private fun loadPinyinCore(context: Context): Engine? = try {
        val src = userFile(context, DictStore.PINYIN_FILE)
        if (src == null) ErrorHint.set("pinyin", "没装拼音词库,现在只有内置小样本(词库管理里下载)") else ErrorHint.clear("pinyin")
        val user = UserData.pinyin(context)
        val cached = if (src != null) DictCache.loadPinyin(context, src, user) else null
        if (cached != null) {
            cached
        } else {
            val texts = ArrayList<String>()
            val compact = ArrayList<String>()
            val freqs = IntBuf()
            val sylLens = ByteBuf()
            val sylStart = IntBuf()
            val sb = StringBuilder()
            openDict(context, DictStore.PINYIN_FILE).bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty() || line[0] == '#') continue
                    val t1 = line.indexOf('\t')
                    if (t1 <= 0) continue
                    val t2 = line.indexOf('\t', t1 + 1)
                    val text = line.substring(0, t1).trim()
                    if (text.isEmpty()) continue
                    val pyEnd = if (t2 < 0) line.length else t2
                    val t3 = if (t2 < 0) -1 else line.indexOf('\t', t2 + 1)
                    // 逐字符扫描拼音列:记下每个音节的长度,拼出不带空格的 compact;遇到非 a-z 的字符整条丢弃
                    sb.setLength(0)
                    val startLens = sylLens.size
                    var cur = 0
                    var ok = true
                    for (idx in t1 + 1 until pyEnd) {
                        val ch = line[idx].lowercaseChar()
                        if (ch in 'a'..'z') {
                            sb.append(ch)
                            cur++
                            if (cur > 127) {   // 音节长度用一个字节存,不可能这么长,当作坏行
                                ok = false
                                break
                            }
                        } else if (ch == ' ' || ch == '\t' || ch == '\r') {
                            if (cur > 0) {
                                sylLens.add(cur.toByte())
                                cur = 0
                            }
                        } else {
                            ok = false
                            break
                        }
                    }
                    if (ok && cur > 0) sylLens.add(cur.toByte())
                    if (!ok || sylLens.size == startLens || sylLens.size - startLens > 255) {   // 缓存里音节数用一个字节存
                        sylLens.size = startLens   // 丢掉这一条已经记下的音节
                        continue
                    }
                    sylStart.add(startLens)
                    texts.add(text)
                    compact.add(sb.toString())
                    freqs.add(
                        if (t2 < 0) 1
                        else line.substring(t2 + 1, if (t3 < 0) line.length else t3).trim().toIntOrNull() ?: 1,
                    )
                }
            }
            sylStart.add(sylLens.size)
            val compactArr = compact.toTypedArray()
            val lensArr = sylLens.toArray()
            val startArr = sylStart.toArray()
            val e = PinyinEngine(
                texts.toTypedArray(), compactArr, buildInitials(compactArr, lensArr, startArr),
                lensArr, startArr, freqs.toArray(), user,
            )
            if (src != null) DictCache.savePinyin(context, src, e)
            e
        }
    } catch (e: Throwable) {
        AppLog.w(TAG, "load pinyin failed", e)
        ErrorHint.set("pinyin", ErrorHint.of("拼音词库加载失败", e))
        null
    }

    fun loadStroke(context: Context): Engine? = try {
        val src = userFile(context, DictStore.STROKE_FILE)
        if (src == null) ErrorHint.set("stroke", "没装笔画词库,现在只有内置小样本(词库管理里下载)") else ErrorHint.clear("stroke")
        val user = UserData.stroke(context)
        val cached = if (src != null) DictCache.loadStroke(context, src, user) else null
        if (cached != null) {
            cached
        } else {
            val texts = ArrayList<String>()
            val codes = ArrayList<String>()
            val freqs = ArrayList<Int>()
            val tfreqs = ArrayList<Int>()
            openDict(context, DictStore.STROKE_FILE).bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty() || line[0] == '#') continue
                    val p = line.split('\t')
                    if (p.size < 2) continue
                    val text = p[0].trim()
                    val code = p[1].trim().lowercase()
                    if (text.isEmpty() || code.isEmpty()) continue
                    if (!code.all { it == 'h' || it == 's' || it == 'p' || it == 'n' || it == 'z' }) continue
                    texts.add(text)
                    codes.add(code)
                    freqs.add(p.getOrNull(2)?.trim()?.toIntOrNull() ?: 1)
                    tfreqs.add(p.getOrNull(3)?.trim()?.toIntOrNull() ?: 0)   // 第 4 列:繁体字频,旧词库没有
                }
            }
            val e = StrokeEngine(texts.toTypedArray(), codes.toTypedArray(), freqs.toIntArray(), user, tfreqs = tfreqs.toIntArray())
            if (src != null) DictCache.saveStroke(context, src, e)
            e
        }
    } catch (e: Throwable) {
        AppLog.w(TAG, "load stroke failed", e)
        ErrorHint.set("stroke", ErrorHint.of("笔画词库加载失败", e))
        null
    }

    /** 英文没有内置样本:词库管理里没下载(文件夹里也没有 english.txt)就返回 null,英文页保持直接上屏。 */
    fun loadEnglish(context: Context): EnglishEngine? = try {
        val f = userFile(context, DictStore.ENGLISH_FILE)
        if (f == null) {
            null
        } else {
            // 双词表很小,每次读文本
            val succ = HashMap<String, Array<String>>()
            val bf = userFile(context, DictStore.ENGLISH_BIGRAM_FILE)
            val cachedBigram = if (bf != null) DictCache.loadBigram(context, bf) else null
            if (cachedBigram != null) {
                succ.putAll(cachedBigram)   // 双词表也走二进制缓存,不用每次读文本、切分、排序
            } else if (bf != null) {
                val tmp = HashMap<String, ArrayList<Pair<String, Int>>>()
                bf.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isEmpty() || line[0] == '#') continue
                        val p = line.split('\t')
                        if (p.size < 3) continue
                        val c = p[2].trim().toIntOrNull() ?: continue
                        tmp.getOrPut(p[0]) { ArrayList() }.add(Pair(p[1], c))
                    }
                }
                for ((k, list) in tmp) {
                    list.sortByDescending { it.second }
                    succ[k] = Array(list.size) { list[it].first }
                }
                DictCache.saveBigram(context, bf, succ)
            }
            val user = UserData.english(context)
            val cached = DictCache.loadEnglish(context, f, succ, user)
            if (cached != null) {
                cached
            } else {
                val words = ArrayList<String>()
                val freqs = ArrayList<Int>()
                f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isEmpty() || line[0] == '#') continue
                        val t = line.indexOf('\t')
                        if (t <= 0) continue
                        val w = line.substring(0, t).trim()
                        if (w.isEmpty()) continue
                        words.add(w)
                        freqs.add(line.substring(t + 1).trim().toIntOrNull() ?: 1)
                    }
                }
                if (words.isEmpty()) {
                    null
                } else {
                    val e = EnglishEngine(words.toTypedArray(), freqs.toIntArray(), succ, user)
                    DictCache.saveEnglish(context, f, e)
                    e
                }
            }
        }
    } catch (e: Throwable) {
        AppLog.w(TAG, "load english failed", e)
        ErrorHint.set("english", ErrorHint.of("英文词库加载失败", e))
        null
    }
}
