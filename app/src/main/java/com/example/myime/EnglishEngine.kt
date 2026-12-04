package com.example.myime

import kotlin.math.abs

/**
 * 英文引擎。
 *  - 补全:输入的字母当前缀,在词表里二分查找;按 词频 + 上一个词的联想加分 + 我的用词加分 排序。
 *  - 纠错:输入不是词、又补不出几个词时,试"少打/多打/打错/打反一个字母"(相邻键打错加分),
 *    都不行再试差两个字母(只对 5~10 个字母的词)。
 *  - 联想:[nextWords] 给出上一个词之后最可能的词(词库的双词表 + 我自己的习惯)。
 * 候选第一个永远是"原样输入"(单独的 i 会变成 I),空格默认按它上屏。
 * kind:0 = 原样输入或补全,1 = 纠错,2 = 联想。
 */
class EnglishEngine(
    internal val words: Array<String>,                // 词的写法,如 I、don't
    internal val freqs: IntArray,
    private val succ: HashMap<String, Array<String>>, // 前词(小写) -> 最常见的后词(小写,按常见程度排好)
    private val user: UserEnglish?,
    order: IntArray? = null,                          // 已经排好的顺序(来自二进制缓存)
) : Engine {

    private val lowerById: Array<String> = Array(words.size) { words[it].lowercase() }
    private val keys: Array<String>
    internal val ids: IntArray
    private val exact = HashMap<String, Int>(words.size * 2)

    /** 上一个已经上屏的词(小写),给补全加联想分。 */
    @Volatile
    var prev: String? = null

    /**
     * 我选过的词(点过哪个候选):和拼音 / 笔画同一套规则(UserFreq),选过的排在没选过的前面,最近选的最靠前。
     * 服务在词库加载好后设置。没有就不排。
     */
    @Volatile
    var pick: UserFreq? = null

    /**
     * 当前英文查询是否已过期;由键盘服务按查询代数设置。
     * 每个线程各存各的:主线程同步查询(候选没回来就按空格)读到的永远是「没过期」,不会读到后台线程留下的旧函数。
     */
    var stale: () -> Boolean
        get() = staleLocal.get() ?: NOT_STALE
        set(v) {
            staleLocal.set(v)
        }

    private val staleLocal = ThreadLocal<() -> Boolean>()
    private val NOT_STALE: () -> Boolean = { false }

    /**
     * 手指落点提示(0.49.0):每个字母键手指偏向哪个相邻键。只在提示对应的输入串正好等于这次查的串时才用(见 LeanHint.fits),
     * 对不上就当没有;不可变对象,后台线程读到旧的也只是被忽略。键盘服务在每次查询前设置。
     */
    @Volatile
    var leanHint: LeanHint? = null

    /** 后台查询做完了:清掉这个线程上的过期函数。 */
    fun clearStale() {
        staleLocal.remove()
    }

    init {
        val ord = order ?: IdxSort.by(words.size) { lowerById[it] }
        ids = ord
        keys = Array(ord.size) { lowerById[ord[it]] }
        for (i in words.indices) exact[lowerById[i]] = i
    }

    fun isKnown(lower: String): Boolean =
        exact.containsKey(lower) || (user?.hasWord(lower) == true)

    private fun displayOf(lower: String): String {
        val id = exact[lower]
        if (id != null) return words[id]
        return user?.displayOf(lower) ?: lower
    }

    private fun userBoost(lower: String, context: String?): Int {
        val u = user ?: return 0
        var b = minOf(u.wordScore(lower), 10) * 120
        if (context != null) b += minOf(u.bigramScore(context, lower), 10) * 150
        return b
    }

    override fun query(code: String): List<Candidate> {
        if (code.isEmpty()) return emptyList()
        val typed = code
        val lower = typed.lowercase()
        val n = typed.length
        val context = prev

        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()
        out.add(Candidate(literalOf(typed, lower), n, 0))
        seen.add(lower)

        // 1. 词表前缀补全:先按 词频+联想 选出一批。
        // 联想加分只有上一个词的后继词才有,所以区间里的词只按词频选,后继词单独算(EnglishPool),不对每个词查哈希表。
        val lo = lowerBound(keys, lower)
        val hi = lowerBound(keys, lower + '\uffff')
        val succList = if (context != null) succ[context] else null
        val pooled = EnglishPool.pick(
            keys, ids, freqs, lowerById, exact, lo, hi, lower, succList, POOL,
            EnglishPool.Stale { stale() },
        ) ?: return out
        val scored = ArrayList<Pair<String, Int>>()
        val inPool = HashSet<String>()
        for (v in pooled) {
            val id = (v and 0xFFFFFFFFL).toInt()
            val s = (v shr 32).toInt()
            val lw = lowerById[id]
            inPool.add(lw)
            scored.add(Pair(lw, s + userBoost(lw, context)))
        }
        // 我学过的、以这个前缀开头的词(可能是词库里没有的新词,也可能没进上面那批)
        val u = user
        if (u != null) {
            for ((lw, _) in u.prefixWords(lower)) {
                if (inPool.contains(lw)) continue
                val id = exact[lw]
                val base = if (id != null) freqs[id] else USER_WORD_BASE
                scored.add(Pair(lw, base + userBoost(lw, context)))
            }
        }
        scored.sortByDescending { it.second }

        // 我点选过的词排在最前面(和拼音 / 笔画一样):这个前缀下点过的最靠前,别的前缀下点过的其次,都是最近点的在前;
        // 没点过的还是按上面的 词频 + 联想 + 用词 排。
        val pk = pick?.takeIf { it.hasLearned() }
        val order = ArrayList<String>(scored.size)
        if (pk != null) {
            val win = pk.recent(lower)
            val front = ArrayList<Pair<String, Long>>()
            val rest = ArrayList<String>()
            for (p in scored) {
                val r = UserFreq.rank(pk, lower, p.first, win, 0L)
                if (r != 0L) front.add(Pair(p.first, r)) else rest.add(p.first)
            }
            front.sortByDescending { it.second }
            for (f in front) order.add(f.first)
            order.addAll(rest)
        } else {
            for (p in scored) order.add(p.first)
        }

        var completions = 0
        for (lw in order) {
            if (completions >= MAX_COMPLETIONS) break
            if (!seen.add(lw)) continue
            out.add(Candidate(applyCase(typed, displayOf(lw)), n, 0))
            completions++
        }

        // 2. 纠错:不是词,而且补不出几个词的时候
        if (n >= 2 && !isKnown(lower) && completions < 3) {
            if (stale()) return out
            val found = corrections(lower, context) ?: return out
            val fixes = found.list
            val fixOrder = if (pk != null) {
                val win = pk.recent(lower)
                fixes.sortedByDescending { UserFreq.rank(pk, lower, it.first, win, 0L) }   // 以前打成这样、点过的改正排前面(同分保持原顺序)
            } else {
                fixes
            }
            // 有把握才允许空格自动改正:最好的一个只差一个字母、而且明显比第二名好;或者我以前打成这样时选过它
            val topWord = if (fixes.isNotEmpty()) fixes[0].first else null
            val clear = found.dist1 && (fixes.size == 1 || fixes[0].second - fixes[1].second >= AUTO_MARGIN)
            for (p in fixOrder) {
                if (!seen.add(p.first)) continue
                val mine = pk != null && UserFreq.rank(pk, lower, p.first, pk.recent(lower), 0L) != 0L
                out.add(Candidate(applyCase(typed, displayOf(p.first)), n, 1, null, mine || (clear && p.first == topWord)))
            }
        } else if (context != null && n in 3..12 && succList != null && !stale()) {
            // 0.49.0:打成了另一个真词(from 打成 form):整词本身没错,没法按「不在词表里」发现。
            // 只在上一个词后面常接的词里找:这个词在上文后面没见过、而上文后面常接的某个词和它只差「相邻两个字母互换」或「按到相邻的键」,
            // 就多给一个候选(最多 1 个、放在补全后面)。只放候选,不会自动改(自动改正只认「不在词表里」的词)
            val like = lookalike(lower, succList, u, context)
            if (like != null && seen.add(like)) out.add(Candidate(applyCase(typed, displayOf(like)), n, 1))
        }
        return out
    }

    /**
     * 上文后面常接的词里,和 typed 只差一处(相邻两个字母互换 / 同一位置按到相邻的键)的那个;没有返回 null。
     * 条件:typed 是词表里的真词,但在上文后面没出现过(词库的联想表和我自己的习惯里都没有)。
     * 计算量:只扫上文的联想表(几十个词),每个词比较一次字符,没有分配。
     */
    private fun lookalike(typed: String, succList: Array<String>, u: UserEnglish?, context: String): String? {
        if (!isKnown(typed)) return null
        for (i in succList.indices) if (succList[i] == typed) return null   // 上文后面本来就常接它
        if (u != null && u.bigramScore(context, typed) > 0) return null     // 我自己也常这么接
        val len = typed.length
        val lh = leanHint
        val leans = if (lh != null && lh.fits(typed)) lh.leans else null
        var best: String? = null
        var bestScore = -1
        for (i in succList.indices) {
            val w = succList[i]
            if (w.length != len || w == typed) continue
            var diff = -1
            var count = 0
            for (k in 0 until len) {
                if (w[k] != typed[k]) {
                    if (count == 0) diff = k
                    count++
                    if (count > 2) break
                }
            }
            if (count == 0 || count > 2) continue
            var score = -1
            if (count == 1) {
                if (adjacent(typed[diff], w[diff])) {
                    // 手指确实偏向了这个键:更像是按错了;落在键中间的(leans 里是空格)不太可能按错
                    score = if (leans != null && leans[diff] == w[diff]) 3 else if (leans != null && leans[diff] == ' ') 1 else 2
                }
            } else if (count == 2 && diff + 1 < len && w[diff] == typed[diff + 1] && w[diff + 1] == typed[diff]) {
                score = 2   // 相邻两个字母互换
            }
            if (score < 0) continue
            // succList 越靠前越常见:同样的把握,靠前的优先
            if (score > bestScore) {
                bestScore = score
                best = w
            }
        }
        return best
    }

    /**
     * 上一个词之后最可能的词:词库的双词表(越靠前越常见)和我自己的习惯合在一起打分,
     * 我连续选得多了就排到前面,但偶然一次不会压过词库里最常见的搭配。
     */
    fun nextWords(prevLower: String): List<Candidate> {
        val score = HashMap<String, Int>()
        val s = succ[prevLower]
        if (s != null) for (i in s.indices) score[s[i]] = 700 - 60 * i
        val u = user
        if (u != null) {
            for ((w, c) in u.nextWords(prevLower)) score[w] = (score[w] ?: 0) + minOf(c, 12) * 250
        }
        if (score.isEmpty()) return emptyList()
        val out = ArrayList<Candidate>()
        for (e in score.entries.sortedByDescending { it.value }) {
            out.add(Candidate(displayOf(e.key), 0, 2))
            if (out.size >= 8) break
        }
        return out
    }

    /** 全小写输入的 i / i'm / i'll 等,按词表里的写法(大写 I)。 */
    private fun literalOf(typed: String, lower: String): String {
        if (typed == lower && lower[0] == 'i') {
            val id = exact[lower]
            if (id != null) {
                val d = words[id]
                if (d.length == lower.length && d[0] == 'I') return d
            }
        }
        return typed
    }

    /** 跟着用户输入的大小写走:首字母大写 → 候选首字母大写;全大写 → 候选全大写。 */
    private fun applyCase(typed: String, word: String): String {
        if (typed.isEmpty() || word.isEmpty()) return word
        var allUpper = typed.length >= 2
        for (ch in typed) {
            if (ch != '\'' && ch !in 'A'..'Z') {
                allUpper = false
                break
            }
        }
        if (allUpper) return word.uppercase()
        if (typed[0] in 'A'..'Z') {
            for (ch in word) if (ch in 'A'..'Z') return word // 词表里本来就有大写(I、iPhone 之类)
            return word.substring(0, 1).uppercase() + word.substring(1)
        }
        return word
    }

    // ------------------------------------------------------------ 纠错

    /** 纠错的结果:list 按分数从高到低(最多 3 个);dist1 = 是靠「差一个字母」找到的(不是差两个字母扫出来的)。 */
    private class Fixes(val list: List<Pair<String, Int>>, val dist1: Boolean)

    private fun corrections(w: String, context: String?): Fixes? {
        val best = HashMap<String, Int>()
        val first = w[0]
        val lh = leanHint
        val leans = if (lh != null && lh.fits(w)) lh.leans else null

        fun consider(cand: String, penalty: Int, bonus: Int) {
            if (cand.isEmpty() || cand == w) return
            val id = exact[cand] ?: return
            var s = freqs[id] - penalty + bonus
            if (cand[0] != first) s -= 250 // 第一个字母很少打错
            val old = best[cand]
            if (old == null || s > old) best[cand] = s
        }

        forEachEdit(w, leans) { cand, penalty, bonus -> consider(cand, penalty, bonus) }
        val dist1 = best.isNotEmpty()

        // 差两个字母:不生成字符串,直接在"同一首字母、长度相差不超过 2"的词里算编辑距离(不产生临时对象)
        if (best.isEmpty() && w.length in 4..12) {
            val lo = lowerBound(keys, first.toString())
            val hi = lowerBound(keys, (first.code + 1).toChar().toString())
            val rows = Array(3) { IntArray(w.length + 3) }
            var scanned = 0
            for (j in lo until hi) {
                if ((scanned++ and 1023) == 0 && stale()) return null
                val k = keys[j]
                if (abs(k.length - w.length) > 2) continue
                if (withinTwo(w, k, rows)) consider(k, 700, 0)
            }
        }
        return Fixes(
            best.entries
                .sortedByDescending { it.value + userBoost(it.key, context) }
                .take(3)
                .map { Pair(it.key, it.value) },
            dist1,
        )
    }

    /** a 和 b 的编辑距离(含相邻互换)是否 <= 2。rows 是 3 行复用的数组,每行长度至少是 b.length + 1。 */
    private fun withinTwo(a: String, b: String, rows: Array<IntArray>): Boolean {
        var p2 = rows[0]
        var p1 = rows[1]
        var cur = rows[2]
        val m = b.length
        for (j in 0..m) p1[j] = j
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = i
            for (j in 1..m) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = minOf(p1[j] + 1, cur[j - 1] + 1, p1[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    v = minOf(v, p2[j - 2] + 1)
                }
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > 2) return false
            val t = p2
            p2 = p1
            p1 = cur
            cur = t
        }
        return p1[m] <= 2
    }

    /** 和 w 差一个字母的所有写法。f(新写法, 扣分, 加分)。 */
    private inline fun forEachEdit(w: String, leans: String?, f: (String, Int, Int) -> Unit) {
        val len = w.length
        // 多打了一个字母
        for (i in 0 until len) f(w.substring(0, i) + w.substring(i + 1), 30, 0)
        // 相邻两个字母打反了
        for (i in 0 until len - 1) {
            if (w[i] == w[i + 1]) continue
            f(w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2), 0, 250)
        }
        // 打错了一个字母(相邻键加分)。有手指落点提示时:手指偏向的那个键加得更多;落在键中间的位置,相邻键加得少
        for (i in 0 until len) {
            val orig = w[i]
            val lean = if (leans != null && i < leans.length) leans[i] else '\u0000'
            for (c in ALPHA) {
                if (c == orig) continue
                val bonus = if (!adjacent(orig, c)) {
                    0
                } else if (lean == '\u0000') {
                    200
                } else if (lean == c) {
                    450
                } else if (lean == ' ') {
                    100
                } else {
                    120
                }
                f(w.substring(0, i) + c + w.substring(i + 1), 100, bonus)
            }
        }
        // 少打了一个字母
        for (i in 0..len) {
            for (c in ALPHA) f(w.substring(0, i) + c + w.substring(i), 60, 0)
        }
    }

    private companion object {
        const val AUTO_MARGIN = 300   // 空格自动改正:最好的改正要比第二名高出这么多分(词频同一把尺子)才算有把握
        const val POOL = 40
        const val MAX_COMPLETIONS = 12
        const val USER_WORD_BASE = 1200
        val ALPHA = "abcdefghijklmnopqrstuvwxyz'".toCharArray()

        // 26 键的位置,用来判断两个字母是不是相邻键
        val KEY_X = FloatArray(26)
        val KEY_Y = FloatArray(26)

        init {
            val rows = arrayOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            val off = floatArrayOf(0f, 0.5f, 1.5f)
            for (r in rows.indices) {
                for (i in rows[r].indices) {
                    val k = rows[r][i] - 'a'
                    KEY_X[k] = off[r] + i
                    KEY_Y[k] = r.toFloat()
                }
            }
        }

        fun adjacent(a: Char, b: Char): Boolean {
            if (a !in 'a'..'z' || b !in 'a'..'z' || a == b) return false
            val dx = abs(KEY_X[a - 'a'] - KEY_X[b - 'a'])
            val dy = abs(KEY_Y[a - 'a'] - KEY_Y[b - 'a'])
            return dx <= 1.01f && dy <= 1f
        }
    }
}
