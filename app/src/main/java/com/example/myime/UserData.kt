package com.example.myime

import android.content.Context
import java.io.File

/**
 * 用户词频学习的数据,只存在应用私有目录(filesDir/user/),不联网、不上传。
 * 输入法服务和词库管理页在同一个进程里,共用这里的单例。
 * 所有方法都加了同步:候选查询在后台线程,学习在主线程。
 */

// 拼音 / 笔画的 UserFreq、中文联想的 UserChain、英文的 UserEnglish 在各自的 Java 文件里(纯 JDK,电脑上能单独测试)。

object UserData {
    private var pinyinFreq: UserFreq? = null
    private var strokeFreq: UserFreq? = null
    private var englishData: UserEnglish? = null
    private var chainData: UserChain? = null
    private var wordsData: UserWords? = null
    private var pickData: UserFreq? = null
    private var charsData: UserChars? = null

    private fun dir(ctx: Context): File {
        val d = File(ctx.applicationContext.filesDir, "user")
        if (!d.isDirectory) d.mkdirs()
        return d
    }

    @Synchronized
    fun pinyin(ctx: Context): UserFreq =
        pinyinFreq ?: UserFreq(File(dir(ctx), "pinyin.txt")).also { pinyinFreq = it }

    @Synchronized
    fun stroke(ctx: Context): UserFreq =
        strokeFreq ?: UserFreq(File(dir(ctx), "stroke.txt")).also { strokeFreq = it }

    @Synchronized
    fun english(ctx: Context): UserEnglish =
        englishData ?: UserEnglish(File(dir(ctx), "english.txt")).also { englishData = it }

    @Synchronized
    fun chain(ctx: Context): UserChain =
        chainData ?: UserChain(File(dir(ctx), "chain.txt")).also { chainData = it }

    @Synchronized
    fun words(ctx: Context): UserWords =
        wordsData ?: UserWords(File(dir(ctx), "words.txt")).also { wordsData = it }

    /** 用过的不同汉字(只增不减,清除学习数据才清空)。多机同步会合并。 */
    @Synchronized
    fun chars(ctx: Context): UserChars =
        charsData ?: UserChars(File(dir(ctx), "chars.txt")) { TradConv.simplify(it) }.also { charsData = it }

    /**
     * 把拼音 / 笔画 / 联想 / 造词几张表里出现过的汉字补进字集(时间用各条记录自己的),返回字集里不同汉字的总数。
     * 字集里已有的不重复记。这样第一次启用时就能数出「之前用过多少个」,别的手机合并进表里的词也会被补进来。
     * 要读几张表(一两万条),几毫秒到几十毫秒;只在打开词库管理页和同步前调用,别放在打字的路径上。
     */
    fun absorbChars(ctx: Context): Int {
        val c = chars(ctx)
        val now = System.currentTimeMillis()
        pinyin(ctx).forEachText { t, ts -> c.absorb(t, ts, now) }
        stroke(ctx).forEachText { t, ts -> c.absorb(t, ts, now) }
        chain(ctx).forEachWord { t, ts -> c.absorb(t, ts, now) }
        words(ctx).forEachWord { t, ts -> c.absorb(t, ts, now) }
        return c.count()
    }

    /** 英文:点选过哪个候选(和拼音 / 笔画同一套「选过的排前面」规则)。只在本机,不参与多机同步。 */
    @Synchronized
    fun englishPick(ctx: Context): UserFreq =
        pickData ?: UserFreq(File(dir(ctx), "english_pick.txt")).also { pickData = it }

    /** 存盘不占着 UserData 的锁:各个 saveIfDirty 写文件很慢,占着锁会让别处取 UserData.chain(...) 等数据对象的线程(查询线程)一起等。 */
    fun saveAll() {
        val pk = synchronized(this) { pickData }
        val pf = synchronized(this) { pinyinFreq }
        val sf = synchronized(this) { strokeFreq }
        val en = synchronized(this) { englishData }
        val ch = synchronized(this) { chainData }
        val wd = synchronized(this) { wordsData }
        val cs = synchronized(this) { charsData }
        pk?.saveIfDirty()
        pf?.saveIfDirty()
        sf?.saveIfDirty()
        en?.saveIfDirty()
        ch?.saveIfDirty()
        wd?.saveIfDirty()
        cs?.saveIfDirty()
    }

    fun clearAll(ctx: Context) {
        pinyin(ctx).clear()
        stroke(ctx).clear()
        english(ctx).clear()
        englishPick(ctx).clear()
        chain(ctx).clear()
        words(ctx).clear()
        chars(ctx).clear()
        LearnSync.noteCleared(ctx)   // 多机同步:清除只清本机,清除之前的记录也不会被别的手机再同步回来
    }
}
