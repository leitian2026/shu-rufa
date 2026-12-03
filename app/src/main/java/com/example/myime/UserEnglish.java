package com.example.myime;

import java.io.File;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 英文用:记打过的词、选过的词、词和词的先后关系(用于联想)。词库里没有的新词出现 2 次才收。
 * 纯 JDK 代码(不依赖 Android),可以脱离手机单独测试(见 tools/UserEnglishSelfTest.java)。
 *
 * 次数的规矩:
 *   - 每学 DECAY_EVERY 次,所有次数乘 3/4,近期习惯权重更高;
 *   - 词库里本来就有的词,次数只用来排序,衰减到 0 就删,没有损失;
 *   - 词库里没有的词(人名、术语,记在 display 里的那些)最低留 1,不会因为衰减被忘掉;
 *     涉及这种词的前后搭配(双词表)同理。它们只在超过上限时才按次数从低往高裁掉。
 * 学习(learn)在主线程,查询在后台线程,所以:
 *   - learn 只记账,不做整理(衰减、超限裁剪);整理放到 saveIfDirty 里(存盘线程)做;
 *   - saveIfDirty 在锁里只做整理和把要写的内容拷出来,写文件放到锁外,不挡查询和选词。
 */
public final class UserEnglish {
    private final File file;
    private final TreeMap<String, Integer> words = new TreeMap<>();   // 小写词 -> 次数(有序,按前缀查找不用扫全表)
    private final HashMap<String, String> display = new HashMap<>();  // 小写词 -> 写法(只记词库里没有的词)
    private final HashMap<String, Integer> pending = new HashMap<>(); // 词库里没有的词,还没到 2 次
    private final HashMap<String, HashMap<String, Integer>> bigrams = new HashMap<>(); // 前词 -> (后词 -> 次数)
    private boolean dirty = false;
    private int events = 0;          // 自上次衰减以来学了多少次
    private boolean loaded = false;

    /** 同一时刻只让一个线程写文件;加锁顺序固定为 saveLock → this,不会死锁。 */
    private final Object saveLock = new Object();

    /** 测试用:写文件之前(在锁外)调用一次,可以在里面等待 / 抛异常来模拟写得很慢 / 写失败。 */
    public static volatile Runnable beforeWriteForTest = null;

    public UserEnglish(File file) {
        this.file = file;
    }

    private void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        try {
            SafeFile.Loaded r = SafeFile.read(file);
            if (r != null) {
                for (String line : r.lines) {
                    String[] p = line.split("\t", -1);
                    if (p.length == 3 && p[0].equals("w")) {
                        Integer c = parseInt(p[2]);
                        if (c != null) words.put(p[1], c);
                    } else if (p.length == 3 && p[0].equals("d")) {
                        display.put(p[1], p[2]);
                    } else if (p.length == 4 && p[0].equals("b")) {
                        Integer c = parseInt(p[3]);
                        if (c == null) continue;
                        HashMap<String, Integer> m = bigrams.get(p[1]);
                        if (m == null) {
                            m = new HashMap<>();
                            bigrams.put(p[1], m);
                        }
                        m.put(p[2], c);
                    }
                }
                if (r.fromBackup) dirty = true;
            } else if (file.isFile()) {
                ErrorHint.INSTANCE.set("learn", "英文用词文件已损坏且没有可用备份,原文件另存为 " + file.getName() + ".corrupt");
            }
        } catch (Exception e) {
            ErrorHint.INSTANCE.set("learn", ErrorHint.INSTANCE.of("用词习惯读取失败", e));
        }
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public synchronized int wordScore(String lower) {
        ensureLoaded();
        Integer c = words.get(lower);
        return c == null ? 0 : c;
    }

    public synchronized boolean hasWord(String lower) {
        ensureLoaded();
        return words.containsKey(lower);
    }

    public synchronized int bigramScore(String prev, String next) {
        ensureLoaded();
        HashMap<String, Integer> m = bigrams.get(prev);
        if (m == null) return 0;
        Integer c = m.get(next);
        return c == null ? 0 : c;
    }

    public synchronized String displayOf(String lower) {
        ensureLoaded();
        return display.get(lower);
    }

    /** 以 prefix(小写)开头的、学过的词,带次数。 */
    public synchronized List<Map.Entry<String, Integer>> prefixWords(String prefix) {
        ensureLoaded();
        List<Map.Entry<String, Integer>> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : words.subMap(prefix, prefix + '\uffff').entrySet()) {
            out.add(new AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue()));
        }
        return out;
    }

    /** prev 之后我最常打的词(最多 8 个,次数从高到低)。 */
    public synchronized List<Map.Entry<String, Integer>> nextWords(String prev) {
        ensureLoaded();
        HashMap<String, Integer> m = bigrams.get(prev);
        if (m == null) return Collections.emptyList();
        List<Map.Entry<String, Integer>> es = new ArrayList<>(m.entrySet());
        es.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<Map.Entry<String, Integer>> out = new ArrayList<>(Math.min(8, es.size()));
        for (int i = 0; i < es.size() && i < 8; i++) {
            out.add(new AbstractMap.SimpleImmutableEntry<>(es.get(i).getKey(), es.get(i).getValue()));
        }
        return out;
    }

    /** known:这个词在词库里。word 是用户实际打出来的写法。 */
    public synchronized void learn(String prev, String word, boolean known) {
        if (word == null || word.isEmpty()) return;
        ensureLoaded();
        String lower = word.toLowerCase(Locale.ROOT);
        Integer have = words.get(lower);
        if (known || have != null) {
            words.put(lower, (have == null ? 0 : have) + 1);
        } else {
            Integer p = pending.get(lower);
            int c = (p == null ? 0 : p) + 1;
            if (c >= 2) {
                words.put(lower, c);
                pending.remove(lower);
            } else {
                if (pending.size() > 2000) pending.clear();
                pending.put(lower, c);
            }
        }
        if (!known && words.containsKey(lower)) display.put(lower, word);
        if (prev != null && words.containsKey(lower)) {
            HashMap<String, Integer> m = bigrams.get(prev);
            if (m == null) {
                m = new HashMap<>();
                bigrams.put(prev, m);
            }
            Integer c = m.get(lower);
            m.put(lower, (c == null ? 0 : c) + 1);
        }
        dirty = true;
        events++;
        // 衰减和超限裁剪不在这里做(选词发生在主线程,遍历 / 排序几万条会卡一下),放到 saveIfDirty 里在存盘线程做
    }

    /** 这个词是不是词库里没有的(只记在 display 里的就是)。 */
    private boolean isUserNew(String w) {
        return display.containsKey(w);
    }

    /** 每学 DECAY_EVERY 次,所有次数乘 3/4,近期习惯权重更高。词库里没有的词、涉及它们的搭配最低留 1。调用方已加锁。 */
    private void age() {
        Iterator<Map.Entry<String, Integer>> wi = words.entrySet().iterator();
        while (wi.hasNext()) {
            Map.Entry<String, Integer> e = wi.next();
            int v = e.getValue() * 3 / 4;
            if (v > 0) {
                e.setValue(v);
            } else if (isUserNew(e.getKey())) {
                e.setValue(1);       // 词库里没有的词:不会被忘掉
            } else {
                wi.remove();         // 词库里有的词:次数只用来排序,忘了没损失
            }
        }
        display.keySet().retainAll(words.keySet());
        Iterator<Map.Entry<String, HashMap<String, Integer>>> rows = bigrams.entrySet().iterator();
        while (rows.hasNext()) {
            Map.Entry<String, HashMap<String, Integer>> row = rows.next();
            String a = row.getKey();
            boolean aNew = isUserNew(a);
            Iterator<Map.Entry<String, Integer>> cols = row.getValue().entrySet().iterator();
            while (cols.hasNext()) {
                Map.Entry<String, Integer> e = cols.next();
                String b = e.getKey();
                boolean keepFloor = aNew || isUserNew(b);   // 涉及词库里没有的词:最低留 1,不要求另一个词还在
                if (!keepFloor && !(words.containsKey(a) && words.containsKey(b))) {
                    cols.remove();
                    continue;
                }
                int v = e.getValue() * 3 / 4;
                if (v > 0) e.setValue(v);
                else if (keepFloor) e.setValue(1);
                else cols.remove();
            }
            if (row.getValue().isEmpty()) rows.remove();
        }
    }

    /** 词数超过上限:留 3/4。按次数从高到低留,次数一样时先留词库里没有的词(它们丢了找不回来)。调用方已加锁。 */
    private void pruneWords() {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(words.entrySet());
        es.sort((a, b) -> {
            int c = Integer.compare(b.getValue(), a.getValue());
            if (c != 0) return c;
            return Boolean.compare(isUserNew(b.getKey()), isUserNew(a.getKey()));
        });
        int keepN = MAX_WORDS * 3 / 4;
        java.util.HashSet<String> keep = new java.util.HashSet<>();
        for (int i = 0; i < es.size() && i < keepN; i++) keep.add(es.get(i).getKey());
        // 搭配先按「哪些词留下」筛(涉及词库里没有的词的搭配,只要求那个词留下),再动 words / display
        Iterator<Map.Entry<String, HashMap<String, Integer>>> rows = bigrams.entrySet().iterator();
        while (rows.hasNext()) {
            Map.Entry<String, HashMap<String, Integer>> row = rows.next();
            String a = row.getKey();
            boolean aNew = isUserNew(a);
            Iterator<Map.Entry<String, Integer>> cols = row.getValue().entrySet().iterator();
            while (cols.hasNext()) {
                String b = cols.next().getKey();
                boolean bNew = isUserNew(b);
                boolean alive = (aNew || bNew)
                        ? ((!aNew || keep.contains(a)) && (!bNew || keep.contains(b)))
                        : (keep.contains(a) && keep.contains(b));
                if (!alive) cols.remove();
            }
            if (row.getValue().isEmpty()) rows.remove();
        }
        words.keySet().retainAll(keep);
        display.keySet().retainAll(keep);
    }

    /** 搭配总数超过上限:按次数从低往高裁掉(次数 1 的先走),留到上限的 3/4 以内。调用方已加锁。 */
    private void pruneBigrams() {
        int total = 0;
        for (HashMap<String, Integer> m : bigrams.values()) total += m.size();
        if (total <= MAX_BIGRAMS) return;
        int[] hist = new int[HIST];
        for (HashMap<String, Integer> m : bigrams.values()) {
            for (int c : m.values()) hist[Math.min(Math.max(c, 1), HIST) - 1]++;
        }
        int target = MAX_BIGRAMS * 3 / 4;
        int kept = 0;
        int lowestKept = HIST + 1;           // 能整档留下的最低次数档
        for (int c = HIST; c >= 1; c--) {    // 从高次数往低累加,看到哪一档会超过 target 就停
            if (kept + hist[c - 1] > target) break;
            kept += hist[c - 1];
            lowestKept = c;
        }
        if (lowestKept > HIST) lowestKept = HIST;   // 连最高档都超过 target(几乎不可能):至少留最高档
        final int cut = lowestKept - 1;             // 次数 <= cut 的裁掉
        Iterator<Map.Entry<String, HashMap<String, Integer>>> rows = bigrams.entrySet().iterator();
        while (rows.hasNext()) {
            Map.Entry<String, HashMap<String, Integer>> row = rows.next();
            row.getValue().values().removeIf(c -> Math.min(Math.max(c, 1), HIST) <= cut);
            if (row.getValue().isEmpty()) rows.remove();
        }
    }

    /** 存盘线程里做的整理:到了衰减次数就衰减,词数 / 搭配数超限就裁。调用方已加锁。 */
    private void maintain() {
        while (events >= DECAY_EVERY) {
            events -= DECAY_EVERY;
            age();
        }
        if (words.size() > MAX_WORDS) pruneWords();
        pruneBigrams();
    }

    public synchronized int count() {
        ensureLoaded();
        return words.size();
    }

    /**
     * 存盘。写文件很慢(隔一阵还要刷盘),所以不能一直占着对象锁:查询(wordScore、prefixWords 等)在后台线程,
     * 选词(learn)在主线程,要是等在这把锁上,键盘收起后台存盘时马上又打字就会卡住。
     * 这里在锁里做三件快事:清「有改动」标记、整理(衰减 / 裁剪)、把要写的行拷成一个字符串;写文件在锁外。
     * 写的过程中又有新学的会重新标上「有改动」,下次再存,不会丢;写失败把标记放回去。
     */
    public void saveIfDirty() {
        synchronized (saveLock) {
            final String text;
            synchronized (this) {
                if (!dirty) return;
                dirty = false;
                maintain();
                text = render();
            }
            try {
                Runnable hook = beforeWriteForTest;
                if (hook != null) hook.run();
                SafeFile.write(file, w -> {
                    char[] buf = new char[8192];
                    for (int i = 0; i < text.length(); i += buf.length) {
                        int n = Math.min(buf.length, text.length() - i);
                        text.getChars(i, i + n, buf, 0);
                        w.write(buf, 0, n);
                    }
                });
                ErrorHint.INSTANCE.clear("learn");
            } catch (Exception e) {
                synchronized (this) {
                    dirty = true;
                }
                ErrorHint.INSTANCE.set("learn", ErrorHint.INSTANCE.of("用词习惯保存失败", e));
            }
        }
    }

    /** 把当前内容拼成要写的行。调用方已加锁。 */
    private String render() {
        StringBuilder sb = new StringBuilder(words.size() * 16 + display.size() * 24 + 64);
        for (Map.Entry<String, Integer> e : words.entrySet()) {
            sb.append("w\t").append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        for (Map.Entry<String, String> e : display.entrySet()) {
            sb.append("d\t").append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        for (Map.Entry<String, HashMap<String, Integer>> row : bigrams.entrySet()) {
            for (Map.Entry<String, Integer> e : row.getValue().entrySet()) {
                sb.append("b\t").append(row.getKey()).append('\t').append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
        }
        return sb.toString();
    }

    public void clear() {
        synchronized (saveLock) {   // 等正在写的存盘写完,不让它在清除之后又把旧数据写回去
            synchronized (this) {
                loaded = true;
                words.clear();
                display.clear();
                pending.clear();
                bigrams.clear();
                events = 0;
                dirty = false;
                SafeFile.deleteAll(file);
            }
        }
    }

    /** 测试用:没整理过的词数 / 搭配数。 */
    public synchronized int bigramCountForTest() {
        int n = 0;
        for (HashMap<String, Integer> m : bigrams.values()) n += m.size();
        return n;
    }

    public static final int MAX_WORDS = 20_000;
    public static final int MAX_BIGRAMS = 80_000;
    public static final int DECAY_EVERY = 300;
    private static final int HIST = 64;
}
