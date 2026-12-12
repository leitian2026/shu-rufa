package com.example.myime

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 词库管理:下载笔画 / 拼音 / 英文词库和搭配模型(也可以从手机本地任意位置导入),存进专门的文件夹,键盘下次弹出时自动加载。
 * 这是本应用里唯一联网的地方,只在点「下载并安装」时才访问网络;「从本地导入」不联网。
 */
class DictManagerActivity : Activity() {

    private class Card(val pack: String) {
        lateinit var status: TextView
        lateinit var source: TextView
        lateinit var bar: ProgressBar
        lateinit var install: Button
        lateinit var importBtn: Button
        lateinit var delete: Button
    }

    private val cards = LinkedHashMap<String, Card>()
    private lateinit var capButton: Button
    private lateinit var userInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = this
        applyPageBackground()
        val pal = Palette(this)
        val pad = dpi(16f)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpi(28f), pad, dpi(36f))
        }

        root.addView(label("词库管理", 28f, bold = true))
        root.addView(
            foldNote(
                "词库存放的文件夹(可手动部署,见下):\n" + DictStore.root(this).absolutePath + "\n\n" +
                    "手动部署:把转换好的 pinyin.txt / stroke.txt / english.txt / english_bigram.txt / gram.bin 直接放进这个文件夹," +
                    "或把原始文件放进其中的 raw/ 子文件夹后点「下载并安装」(下载失败时会用 raw/ 里已有的文件转换)。" +
                    "装好后回到输入框,键盘会自动重新加载。没装时拼音/笔画用内置小样本,英文页没有补全。\n\n" +
                    "也可以点每张卡片里的「从本地导入」,在手机任意位置选词库文件(可多选,zip 会自动展开),导入后自动转换并装好。",
                selectable = true,
            ).apply { setPadding(0, dpi(4f), 0, 0) },
        )

        // ---- 词库
        root.addView(sectionHeader("词库"))
        addCard(
            root, DictPacks.STROKE, "笔画词库",
            "rime-stroke 笔画字表(含繁体和扩展区生僻字),字频取自雾凇 8105 字表。",
        )
        addCard(
            root, DictPacks.PINYIN, "拼音词库",
            "雾凇拼音:8105 字表 + 基础词库 + 扩展词库 + 41448 大字表(生僻字),再加朙月拼音(繁体字)。" +
                "下载量较大,建议连 Wi-Fi;转换需要几十秒。",
        )
        capButton = smallButton().apply {
            setOnClickListener { cycleCap() }
        }
        val capCard = settingsCard()
        capCard.addView(capButton, smallButtonParams())
        root.addView(capCard, cardParams().apply { bottomMargin = dpi(10f) })
        addCard(
            root, DictPacks.ENGLISH, "英文词库",
            "Norvig 整理的谷歌语料词频:单词(前缀补全、纠错)+ 双词(下一个词联想),约 10 MB。",
        )
        addCard(
            root, DictPacks.GRAM, "搭配模型(整句更准)",
            "记录哪些字经常连在一起(数据:万象语法模型,CC BY 4.0,精简成常用词的搭配;新版还带「上文 3 个字 + 整个词」,装新版文件整句更准)。" +
                "装了以后,长句拼音里 在建/再见、的/得 这类同音词会按上下文选对。没有默认下载地址," +
                "请点「从本地导入」选手机上的 gram.bin(zip 也行),或在「自定义来源」填 gram.bin 的地址。",
        )
        // 自带的联想数据:不用装,这里只写来源(CC BY-SA 3.0 要求署名)
        val assocCard = settingsCard()
        assocCard.addView(label("联想数据(自带,不用安装):上一个词 → 下一个词 / 下一个字,约 5 MB。数据来自 Sunpinyin 语言模型(open-gram 项目,CC BY-SA 3.0),预先算好放在 App 里。", 13f, alpha = 0.8f))
        root.addView(assocCard, cardParams().apply { bottomMargin = dpi(10f) })

        // ---- 网络
        root.addView(sectionHeader("网络"))
        val net = settingsCard()
        net.addView(foldNote("下载地址在 GitHub / norvig.com。连不上时可以填一个镜像前缀(会先试 前缀+原地址,再直连),留空 = 直连。"))
        val mirror = EditText(this).apply {
            hint = "镜像前缀,例如 https://你的镜像/"
            setText(DictConfig.mirror(this@DictManagerActivity))
            setSingleLine(true)
            textSize = 14f
            setTextColor(pal.text)
            setHintTextColor(pal.textFaint)
            background = fieldBackground()
            setPadding(dpi(12f), dpi(10f), dpi(12f), dpi(10f))
        }
        net.addView(mirror)
        net.addView(
            primaryButton("保存镜像前缀").apply {
                setOnClickListener {
                    DictConfig.setMirror(this@DictManagerActivity, mirror.text.toString())
                    Toast.makeText(this@DictManagerActivity, "已保存", Toast.LENGTH_SHORT).show()
                }
            },
            smallButtonParams().apply { topMargin = dpi(10f) },
        )
        root.addView(net, cardParams())

        // ---- 按键
        root.addView(sectionHeader("按键"))
        val keys = settingsCard()
        keys.addView(
            switchRow("按键震动", DictConfig.haptic(this), "关掉可省电") { v -> DictConfig.setHaptic(this, v) },
        )
        root.addView(keys, cardParams())

        // ---- 学习
        root.addView(sectionHeader("词频学习"))
        val learn = settingsCard()
        learn.addView(
            foldNote(
                "选过的候选会排得更靠前;英文还会记住你常打的新词和词的先后顺序。只存在本机应用私有目录,不上传。" +
                    "密码框、网址/邮箱框,以及应用声明不要建议/个性化学习的输入框里不记录。",
            ),
        )
        learn.addView(switchRow("记录并使用我的用词", DictConfig.learn(this)) { v -> DictConfig.setLearn(this, v) })
        learn.addView(rowDivider())
        learn.addView(
            switchRow("英文:按空格时自动改正拼错的词", DictConfig.autoCorrect(this), "默认只在候选里给出") { v ->
                DictConfig.setAutoCorrect(this, v)
            },
        )
        learn.addView(rowDivider())
        learn.addView(
            switchRow("按键偏移校正", DictConfig.touchBias(this), "学你按键习惯的偏移,边界上的键少按错;只存在本机") { v ->
                DictConfig.setTouchBias(this, v)
            },
        )
        learn.addView(
            smallButton("重置按键偏移校正").apply {
                setOnClickListener {
                    DictConfig.resetTouchBias(applicationContext)
                    android.widget.Toast.makeText(this@DictManagerActivity, "已重置,下次弹出键盘从零开始学", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            smallButtonParams(),
        )
        learn.addView(rowDivider())
        learn.addView(
            switchRow("拼音:停下来后试相邻键整句改正", DictConfig.nearKey(this), "输入停约 0.35 秒后试一次,有把握的只在左边给「是不是 xxx」,不动候选") { v ->
                DictConfig.setNearKey(this, v)
            },
        )
        userInfo = label("", 13f, alpha = 0.7f).apply { setPadding(0, dpi(8f), 0, dpi(4f)) }
        learn.addView(userInfo)
        learn.addView(
            smallButton("清除学习数据").apply {
                setOnClickListener {
                    val pad = dpi(16f)
                    val box = LinearLayout(this@DictManagerActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(pad, pad / 2, pad, 0)
                    }
                    box.addView(label("拼音、笔画、英文的词频学习记录都会删除,无法恢复。\n确认要清除,请在下面输入「清除」两个字。", 14f))
                    val input = EditText(this@DictManagerActivity).apply {
                        hint = "清除"
                        isSingleLine = true
                        inputType = android.text.InputType.TYPE_CLASS_TEXT
                    }
                    box.addView(input)
                    val dlg = AlertDialog.Builder(this@DictManagerActivity)
                        .setView(box)
                        .setPositiveButton("确认清除") { _, _ ->
                            UserData.clearAll(applicationContext)
                            refresh()
                        }
                        .setNegativeButton("取消", null)
                        .showPage()
                    // 输入的正好是「清除」两个字,确认键才能按
                    val ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                    ok.isEnabled = false
                    input.addTextChangedListener(object : android.text.TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                        override fun afterTextChanged(s: android.text.Editable?) {
                            ok.isEnabled = s?.toString()?.trim() == "清除"
                        }
                    })
                }
            },
            smallButtonParams(),
        )
        root.addView(learn, cardParams())

        // ---- 候选数量
        root.addView(sectionHeader("候选数量"))
        val cand = settingsCard()
        cand.addView(
            foldNote(
                "拼音每次最多给出多少个词候选(整句、联想、表情不算在内)。少一点:查词和候选栏都少做事,更省电;" +
                    "多一点:能翻到更靠后的词。默认 30,下次弹出键盘生效。笔画和英文不受影响。",
            ),
        )
        val candNow = DictConfig.candidates(this)
        val candGroup = android.widget.RadioGroup(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (n in intArrayOf(15, 30, 50, 80)) {
            candGroup.addView(
                android.widget.RadioButton(this).apply {
                    id = View.generateViewId()
                    text = if (n == 30) "30(默认)" else "$n"
                    textSize = 15f
                    setTextColor(pal.text)
                    minHeight = dpi(48f)
                    isChecked = n == candNow
                    setOnCheckedChangeListener { _, v ->
                        if (v) DictConfig.setCandidates(this@DictManagerActivity, n)
                    }
                },
            )
        }
        cand.addView(candGroup)
        root.addView(cand, cardParams())

        // ---- 模糊音
        root.addView(sectionHeader("模糊音"))
        val fz = settingsCard()
        fz.addView(
            foldNote(
                "勾选后,打成相近的音也能出候选,例如勾了 z / zh,打 zi 也能找到「知」。" +
                    "勾的越多候选越杂,只勾你真的会混的。第一次用时会在后台花一两秒建一份索引,多占一点内存;全不勾就没有任何开销。" +
                    "打了分词符 ' 的输入不使用模糊音。",
            ),
        )
        val fuzzyItems = listOf(
            "z / zh(zi ≈ zhi)" to Fuzzy.ZH,
            "c / ch(ci ≈ chi)" to Fuzzy.CH,
            "s / sh(si ≈ shi)" to Fuzzy.SH,
            "an / ang(xian ≈ xiang)" to Fuzzy.ANG,
            "en / eng(fen ≈ feng)" to Fuzzy.ENG,
            "in / ing(xin ≈ xing)" to Fuzzy.ING,
            "l / n(lan ≈ nan)" to Fuzzy.LN,
            "f / h(fu ≈ hu)" to Fuzzy.FH,
        )
        for ((name, bit) in fuzzyItems) {
            fz.addView(rowDivider())
            fz.addView(
                switchRow(name, (DictConfig.fuzzy(this) and bit) != 0) { v ->
                    val cur = DictConfig.fuzzy(this)
                    DictConfig.setFuzzy(this, if (v) cur or bit else cur and bit.inv())
                },
            )
        }
        root.addView(fz, cardParams())

        setContentView(pageScroll(root))
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ 界面搭建

    /** 6.0 显示成 6,7.5 显示成 7.5。 */

    private fun label(text: String, sp: Float, bold: Boolean = false, alpha: Float = 1f): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sp
            this.alpha = alpha
            setTextColor(Palette(this@DictManagerActivity).text)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun addCard(root: LinearLayout, pack: String, title: String, desc: String) {
        val card = Card(pack)
        val box = settingsCard().apply { setPadding(dpi(16f), dpi(14f), dpi(16f), dpi(8f)) }
        box.addView(label(title, 17f, bold = true))
        box.addView(foldNote(desc))
        card.status = label("", 14f)
        box.addView(card.status)
        card.source = label("", 12f, alpha = 0.7f)
        box.addView(card.source)
        card.bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
        }
        box.addView(card.bar)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        card.install = primaryButton("").apply { setOnClickListener { onInstallClick(pack) } }
        card.delete = smallButton("删除").apply {
            setOnClickListener {
                if (busyPack == null) {
                    DictInstaller.delete(applicationContext, pack)
                    notes.remove(pack)
                    refresh()
                }
            }
        }
        val customBtn = smallButton("自定义来源").apply { setOnClickListener { showCustomDialog(pack, title) } }
        card.importBtn = smallButton("从本地导入").apply { setOnClickListener { pickLocal(pack) } }
        row.addView(card.install, smallButtonParams())
        row.addView(customBtn, smallButtonParams())
        row.addView(card.delete, smallButtonParams())
        box.addView(row)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(card.importBtn, smallButtonParams())
        box.addView(row2)

        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        lp.bottomMargin = dpi(10f)
        root.addView(box, lp)
        cards[pack] = card
    }

    // ------------------------------------------------------------ 状态

    private fun sizeText(b: Long): String =
        if (b >= 1048576) String.format(Locale.US, "%.1f MB", b / 1048576.0)
        else String.format(Locale.US, "%d KB", b / 1024)

    private fun statusText(pack: String): String {
        val outs = DictPacks.outputs(pack)
        val f = DictStore.file(this, outs[0])
        val base = if (f.isFile && f.length() > 0) {
            val cnt = DictConfig.metaCount(this, pack)
            val c = if (cnt >= 0) " · $cnt 条" else ""
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))
            "已安装$c · ${sizeText(f.length())} · $date"
        } else if (pack == DictPacks.ENGLISH) {
            "未安装(英文页没有补全)"
        } else if (pack == DictPacks.GRAM) {
            "未安装(整句只按词频选词)"
        } else {
            "未安装(使用内置小样本)"
        }
        val note = notes[pack]
        return if (note == null) base else "$base\n$note"
    }

    fun refresh() {
        val busy = busyPack
        for ((pack, card) in cards) {
            val installed = DictStore.file(this, DictPacks.outputs(pack)[0]).isFile
            card.status.text = statusText(pack)
            val customN = DictConfig.customUrls(this, pack).size
            card.source.text = if (customN == 0) "下载来源:默认" else "下载来源:自定义($customN 个地址)"
            val mine = busy == pack
            card.bar.visibility = if (mine) View.VISIBLE else View.GONE
            card.install.text = if (mine) "取消" else if (installed) "重新下载并更新" else "下载并安装"
            card.install.isEnabled = busy == null || mine
            card.importBtn.isEnabled = busy == null
            card.delete.isEnabled = busy == null && installed
        }
        capButton.text = "拼音词条上限:${DictConfig.pinyinCap(this) / 10000} 万(点击切换,重新安装后生效;单字不受限)"
        capButton.isEnabled = busy == null
        userInfo.text = "已学习:拼音 ${UserData.pinyin(this).count()} 个 · 笔画 ${UserData.stroke(this).count()} 个 · " +
            "英文 ${UserData.english(this).count()} 个词 · 联想 ${UserData.chain(this).count()} 条" +
            "\n已用过不同汉字:${UserData.absorbChars(this)} 个" +
            (ErrorHint.all()?.let { "\n最近错误:\n$it" } ?: "")
    }

    private fun customHint(pack: String): String = when (pack) {
        DictPacks.PINYIN ->
            "每行一个地址(http/https),按顺序合并。每个文件是 Rime 的 *.dict.yaml,或「词<Tab>拼音(音节空格分开)<Tab>词频」文本。"
        DictPacks.GRAM ->
            "填一行:搭配模型包 gram.bin 的下载地址(http/https)。文件头不对会被拒绝,不会覆盖现有的。"
        DictPacks.STROKE ->
            "第 1 行:笔画字表(Rime stroke.dict.yaml 格式)。\n第 2 行(可选):字频表(Rime 格式,用来决定常用字排前面)。\n第 3 行(可选):繁体字频表(Rime 格式,如朙月拼音,用来让常用的繁体字排前面)。"
        else ->
            "第 1 行:单词词频(每行「词<Tab>次数」,按次数从高到低)。\n第 2 行(可选):双词词频(每行「词1 词2<Tab>次数」,用来做下一个词联想)。"
    }

    private fun showCustomDialog(pack: String, title: String) {
        if (busyPack != null) return
        val pad = dpi(16f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        box.addView(label(customHint(pack) + "\n留空 = 用默认来源。连不上时可以在页面下方填镜像前缀。", 13f, alpha = 0.7f))
        val input = EditText(this).apply {
            hint = "https://example.com/xxx.dict.yaml"
            setText(DictConfig.customText(this@DictManagerActivity, pack))
            minLines = 3
            maxLines = 8
            isSingleLine = false
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            gravity = android.view.Gravity.TOP
        }
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle("$title · 自定义来源")
            .setView(box)
            .setPositiveButton("保存并下载") { _, _ ->
                val text = input.text.toString()
                val hasUrl = text.lines().any { it.trim().startsWith("http://") || it.trim().startsWith("https://") }
                if (text.isNotBlank() && !hasUrl) {
                    Toast.makeText(this, "地址要以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
                } else {
                    DictConfig.setCustomText(this, pack, text)
                    refresh()
                    if (busyPack == null) startInstall(pack)
                }
            }
            .setNegativeButton("恢复默认") { _, _ ->
                DictConfig.setCustomText(this, pack, "")
                refresh()
                Toast.makeText(this, "已恢复默认来源,点「下载并更新」生效", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("取消", null)
            .showPage()
    }

    private fun showProgress(pack: String, text: String, frac: Float) {
        val card = cards[pack] ?: return
        card.bar.visibility = View.VISIBLE
        card.bar.progress = (frac.coerceIn(0f, 1f) * 1000).toInt()
        card.status.text = text
    }

    private fun cycleCap() {
        val options = listOf(100_000, 200_000, 400_000)
        val cur = DictConfig.pinyinCap(this)
        val next = options[(options.indexOf(cur) + 1) % options.size]
        DictConfig.setPinyinCap(this, next)
        refresh()
    }

    // ------------------------------------------------------------ 下载安装

    private fun onInstallClick(pack: String) {
        val busy = busyPack
        if (busy == pack) {
            cancelFlag.set(true)
            notes[pack] = "正在取消…"
            refresh()
            return
        }
        if (busy != null) return
        startInstall(pack)
    }

    private fun startInstall(pack: String) {
        busyPack = pack
        cancelFlag.set(false)
        notes.remove(pack)
        refresh()
        val ctx = applicationContext
        Thread {
            val msg: String = try {
                DictInstaller.install(ctx, pack, cancelFlag) { text, frac ->
                    ui.post { active?.showProgress(pack, text, frac) }
                }
            } catch (e: CancelledException) {
                "已取消"
            } catch (e: OutOfMemoryError) {
                "内存不足,请把拼音词条上限调低后重试"
            } catch (e: Throwable) {
                "失败:" + (e.message ?: e.javaClass.simpleName)
            }
            ui.post {
                busyPack = null
                notes[pack] = msg
                active?.refresh()
            }
        }.also { it.name = "dict-install" }.start()
    }

    // ------------------------------------------------------------ 从本地导入

    private fun importHint(pack: String): String = when (pack) {
        DictPacks.GRAM -> "选 gram.bin(也可以选压缩过的 zip)。"
        DictPacks.PINYIN -> "可以多选:Rime 的 *.dict.yaml,或「词<Tab>拼音<Tab>词频」文本,也可以是它们的 zip,按顺序合并。"
        DictPacks.STROKE -> "可以多选:笔画字表(文件名带 stroke 的排最前),可选字频表、繁体字频表;也可以是 zip。"
        else -> "可以多选:单词词频(词<Tab>次数),可选双词词频(文件名带 2w 或 bigram);也可以是 zip。"
    }

    /** 打开系统的文件选择器,可以在手机上任意位置选文件(允许多选)。 */
    private fun pickLocal(pack: String) {
        if (busyPack != null) return
        importPack = pack
        Toast.makeText(this, importHint(pack), Toast.LENGTH_LONG).show()
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivityForResult(i, REQ_IMPORT)
        } catch (e: Exception) {
            importPack = null
            Toast.makeText(this, "这台手机没有文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT) return
        val pack = importPack
        importPack = null
        if (pack == null || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        startImport(pack, uris)
    }

    /** 文件显示名(选择器里看到的名字);查不到用 uri 的最后一段。 */
    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        } catch (e: Exception) {
            // 查不到就用下面的备用名
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    private fun startImport(pack: String, uris: List<Uri>) {
        if (busyPack != null) return
        busyPack = pack
        cancelFlag.set(false)
        notes.remove(pack)
        refresh()
        val ctx = applicationContext
        val resolver = ctx.contentResolver
        // 文件名要在界面线程里先取好(选择器给的临时授权跟着这个页面)
        val named = uris.map { it to displayName(it) }
        Thread {
            val dir = File(ctx.cacheDir, "import_pick")
            val msg: String = try {
                dir.deleteRecursively()
                dir.mkdirs()
                val picked = ArrayList<File>()
                for ((idx, p) in named.withIndex()) {
                    val (uri, name) = p
                    if (cancelFlag.get()) throw CancelledException()
                    ui.post { active?.showProgress(pack, "读取 $name", 0.05f * idx / named.size) }
                    // 每个文件放在自己的子文件夹里:保留原文件名(名字里的 stroke / 2w 等提示还在),也不会重名
                    val safe = name.replace('/', '_').replace('\\', '_').ifBlank { "file" }
                    val sub = File(dir, idx.toString())
                    sub.mkdirs()
                    val dest = File(sub, safe)
                    (resolver.openInputStream(uri) ?: throw IOException("打不开 $name")).use { input ->
                        dest.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelFlag.get()) throw CancelledException()
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                            }
                        }
                    }
                    picked.add(dest)
                }
                DictInstaller.importLocal(ctx, pack, picked, cancelFlag) { text, frac ->
                    ui.post { active?.showProgress(pack, text, frac) }
                }
            } catch (e: CancelledException) {
                "已取消"
            } catch (e: OutOfMemoryError) {
                "内存不足,请把拼音词条上限调低后重试"
            } catch (e: Throwable) {
                "导入失败:" + (e.message ?: e.javaClass.simpleName)
            } finally {
                dir.deleteRecursively()
            }
            ui.post {
                busyPack = null
                notes[pack] = msg
                active?.refresh()
            }
        }.also { it.name = "dict-import" }.start()
    }

    private companion object {
        const val REQ_IMPORT = 41

        /** 正在等文件选择器结果的词库包(选择器是另一个页面,页面重建也不丢)。 */
        @Volatile
        var importPack: String? = null

        // 安装线程在整个进程里只有一个;页面被关掉再打开,还能看到进行中的状态
        @Volatile
        var busyPack: String? = null
        val cancelFlag = AtomicBoolean(false)
        val notes = HashMap<String, String>()

        @Volatile
        var active: DictManagerActivity? = null
        val ui = Handler(Looper.getMainLooper())
    }
}
