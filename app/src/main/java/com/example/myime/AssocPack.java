package com.example.myime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 联想用的「上一个词 → 下一个词 / 下一个字」小表(assoc.bin,放在 assets 里,从 Sunpinyin 的语言模型预先算好,见 tools/assoc/)。
 * 每个上文词只存概率最高的几个下一个词和下一个字,查一次 = 一次二分查找 + 解出十几个很短的字符串,不做任何试探。
 *
 * 文件格式(全部小端):
 *   0  魔数 "ASSOCPK1"(8 字节)  8 版本 u32  12 条数 nKeys  16 词数 nWords  20 键区字节数  24 词区字节数  28 记录区字节数
 *   32 keyOff[nKeys+1](u32)  wordOff[nWords+1](u32)  recOff[nKeys+1](u32)  键区(UTF-8)  词区(UTF-8)  记录区
 *   记录:u8 词数 nW,u8 字数 nC,nW 个词号(u32),nC 个字(u16,UTF-16 单元)
 * 键按 UTF-8 字节序排好;空字符串「」那一条是全局最常用的词和字,别的上文词不够数时拿它补满。
 */
public final class AssocPack {
    public static final int FORMAT_VERSION = 1;
    public static final int MAX_WORDS = 12;   // 每个上文词最多存几个下一个词
    public static final int MAX_CHARS = 8;    // 每个上文词最多存几个下一个字

    private static final byte[] MAGIC = "ASSOCPK1".getBytes(StandardCharsets.US_ASCII);
    private static final int HEADER = 32;

    /** 一条上文词的数据(打包用)。 */
    public static final class Entry {
        public final String key;
        public final String[] words;
        public final String chars;
        public Entry(String key, String[] words, String chars) {
            this.key = key;
            this.words = words;
            this.chars = chars;
        }
    }

    private final byte[] d;
    private final int nKeys, nWords;
    private final int keyOffPos, wordOffPos, recOffPos, keyBlob, wordBlob, recBlob;
    private final int globalIdx;   // 空字符串那一条的下标,没有就是 -1

    private AssocPack(byte[] d, int nKeys, int nWords, int keyOffPos, int wordOffPos, int recOffPos,
                      int keyBlob, int wordBlob, int recBlob) {
        this.d = d;
        this.nKeys = nKeys;
        this.nWords = nWords;
        this.keyOffPos = keyOffPos;
        this.wordOffPos = wordOffPos;
        this.recOffPos = recOffPos;
        this.keyBlob = keyBlob;
        this.wordBlob = wordBlob;
        this.recBlob = recBlob;
        this.globalIdx = nKeys > 0 && u32(keyOffPos + 4) == u32(keyOffPos) ? 0 : -1;
    }

    // ---------------------------------------------------------------- 读

    /** 校验并打开;格式不对抛 IOException。 */
    public static AssocPack open(byte[] d) throws IOException {
        if (d == null || d.length < HEADER) throw new IOException("联想数据太短");
        for (int i = 0; i < MAGIC.length; i++) if (d[i] != MAGIC[i]) throw new IOException("联想数据格式不对");
        if (u32(d, 8) != FORMAT_VERSION) throw new IOException("联想数据版本不支持");
        long nKeys = u32(d, 12) & 0xFFFFFFFFL, nWords = u32(d, 16) & 0xFFFFFFFFL;
        long keyLen = u32(d, 20) & 0xFFFFFFFFL, wordLen = u32(d, 24) & 0xFFFFFFFFL, recLen = u32(d, 28) & 0xFFFFFFFFL;
        if (nKeys > 10_000_000L || nWords > 10_000_000L) throw new IOException("联想数据条数不对");
        long keyOffPos = HEADER;
        long wordOffPos = keyOffPos + 4 * (nKeys + 1);
        long recOffPos = wordOffPos + 4 * (nWords + 1);
        long keyBlob = recOffPos + 4 * (nKeys + 1);
        long wordBlob = keyBlob + keyLen;
        long recBlob = wordBlob + wordLen;
        if (recBlob + recLen != d.length) throw new IOException("联想数据长度不对");
        AssocPack p = new AssocPack(d, (int) nKeys, (int) nWords, (int) keyOffPos, (int) wordOffPos, (int) recOffPos,
                (int) keyBlob, (int) wordBlob, (int) recBlob);
        // 三张偏移表都要从 0 单调增加到各自区的长度
        p.checkOffsets(p.keyOffPos, p.nKeys, keyLen, "键");
        p.checkOffsets(p.wordOffPos, p.nWords, wordLen, "词");
        p.checkOffsets(p.recOffPos, p.nKeys, recLen, "记录");
        return p;
    }

    private void checkOffsets(int pos, int n, long total, String what) throws IOException {
        long prev = 0;
        if (u32(pos) != 0) throw new IOException("联想数据" + what + "偏移不对");
        for (int i = 1; i <= n; i++) {
            long v = u32(pos + 4 * i) & 0xFFFFFFFFL;
            if (v < prev || v > total) throw new IOException("联想数据" + what + "偏移不对");
            prev = v;
        }
        if (prev != total) throw new IOException("联想数据" + what + "偏移不对");
    }

    public int size() { return nKeys; }

    /** key 后面最可能接的词(最多 max 个);key 查不到就用它末 2 个字、末 1 个字查,都没有用全局最常用的;不够数用全局的补满。 */
    public List<String> nextWords(String key, int max) {
        return collect(key, max, true);
    }

    /** key 后面最可能接的字(最多 max 个),规则同 nextWords。 */
    public List<String> nextChars(String key, int max) {
        return collect(key, max, false);
    }

    private List<String> collect(String key, int max, boolean words) {
        if (max <= 0) return Collections.emptyList();
        ArrayList<String> out = new ArrayList<>(max);
        int idx = resolve(key);
        if (idx >= 0) append(idx, words, max, out);
        if (out.size() < max && globalIdx >= 0 && idx != globalIdx) append(globalIdx, words, max, out);
        return out;
    }

    private int resolve(String key) {
        if (key == null || key.isEmpty()) return globalIdx;
        int i = find(key);
        if (i >= 0) return i;
        int n = key.length();
        if (n > 2) {
            i = find(key.substring(n - 2));
            if (i >= 0) return i;
        }
        if (n > 1) {
            i = find(key.substring(n - 1));
            if (i >= 0) return i;
        }
        return globalIdx;
    }

    private void append(int idx, boolean words, int max, ArrayList<String> out) {
        int p = recBlob + u32(recOffPos + 4 * idx);
        int nW = d[p] & 0xFF, nC = d[p + 1] & 0xFF;
        p += 2;
        if (words) {
            for (int i = 0; i < nW && out.size() < max; i++) {
                int id = u32(p + 4 * i);
                if (id < 0 || id >= nWords) continue;
                String w = word(id);
                if (!out.contains(w)) out.add(w);
            }
        } else {
            p += 4 * nW;
            for (int i = 0; i < nC && out.size() < max; i++) {
                int c = (d[p + 2 * i] & 0xFF) | ((d[p + 2 * i + 1] & 0xFF) << 8);
                String s = String.valueOf((char) c);
                if (!out.contains(s)) out.add(s);
            }
        }
    }

    private String word(int id) {
        int a = u32(wordOffPos + 4 * id), b = u32(wordOffPos + 4 * (id + 1));
        return new String(d, wordBlob + a, b - a, StandardCharsets.UTF_8);
    }

    /** 二分查找 key,没有返回 -1。 */
    int find(String key) {
        byte[] q = key.getBytes(StandardCharsets.UTF_8);
        int lo = 0, hi = nKeys - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int a = keyBlob + u32(keyOffPos + 4 * mid), b = keyBlob + u32(keyOffPos + 4 * (mid + 1));
            int c = compare(d, a, b - a, q);
            if (c == 0) return mid;
            if (c < 0) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static int compare(byte[] a, int off, int len, byte[] q) {
        int n = Math.min(len, q.length);
        for (int i = 0; i < n; i++) {
            int x = a[off + i] & 0xFF, y = q[i] & 0xFF;
            if (x != y) return x < y ? -1 : 1;
        }
        return Integer.compare(len, q.length);
    }

    private int u32(int p) { return u32(d, p); }

    private static int u32(byte[] a, int p) {
        return (a[p] & 0xFF) | ((a[p + 1] & 0xFF) << 8) | ((a[p + 2] & 0xFF) << 16) | ((a[p + 3] & 0xFF) << 24);
    }

    // ---------------------------------------------------------------- 写(打包工具和自测用)

    /** 打包。key 不能重复;words 最多取前 MAX_WORDS 个,chars 最多取前 MAX_CHARS 个(只收基本平面的字,别的丢掉)。 */
    public static byte[] build(List<Entry> entries) {
        List<Entry> es = new ArrayList<>(entries);
        Map<String, byte[]> kb = new HashMap<>();
        for (Entry e : es) kb.put(e.key, e.key.getBytes(StandardCharsets.UTF_8));
        es.sort((a, b) -> compareBytes(kb.get(a.key), kb.get(b.key)));
        for (int i = 1; i < es.size(); i++) {
            if (es.get(i).key.equals(es.get(i - 1).key)) throw new IllegalArgumentException("重复的上文词:" + es.get(i).key);
        }
        LinkedHashMap<String, Integer> wordIds = new LinkedHashMap<>();
        for (Entry e : es) {
            for (int i = 0; i < Math.min(e.words.length, MAX_WORDS); i++) wordIds.putIfAbsent(e.words[i], wordIds.size());
        }
        int nK = es.size(), nW = wordIds.size();
        java.io.ByteArrayOutputStream keyB = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream wordB = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream recB = new java.io.ByteArrayOutputStream();
        int[] keyOff = new int[nK + 1], wordOff = new int[nW + 1], recOff = new int[nK + 1];
        for (int i = 0; i < nK; i++) {
            keyOff[i] = keyB.size();
            byte[] k = kb.get(es.get(i).key);
            keyB.write(k, 0, k.length);
        }
        keyOff[nK] = keyB.size();
        int wi = 0;
        for (String w : wordIds.keySet()) {
            wordOff[wi++] = wordB.size();
            byte[] x = w.getBytes(StandardCharsets.UTF_8);
            wordB.write(x, 0, x.length);
        }
        wordOff[nW] = wordB.size();
        for (int i = 0; i < nK; i++) {
            recOff[i] = recB.size();
            Entry e = es.get(i);
            int nw = Math.min(e.words.length, MAX_WORDS);
            StringBuilder cs = new StringBuilder();
            for (int k = 0; k < e.chars.length() && cs.length() < MAX_CHARS; k++) {
                char c = e.chars.charAt(k);
                if (!Character.isSurrogate(c)) cs.append(c);
            }
            recB.write(nw);
            recB.write(cs.length());
            for (int k = 0; k < nw; k++) writeU32(recB, wordIds.get(e.words[k]));
            for (int k = 0; k < cs.length(); k++) {
                recB.write(cs.charAt(k) & 0xFF);
                recB.write((cs.charAt(k) >>> 8) & 0xFF);
            }
        }
        recOff[nK] = recB.size();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(MAGIC, 0, MAGIC.length);
        writeU32(out, FORMAT_VERSION);
        writeU32(out, nK);
        writeU32(out, nW);
        writeU32(out, keyB.size());
        writeU32(out, wordB.size());
        writeU32(out, recB.size());
        for (int v : keyOff) writeU32(out, v);
        for (int v : wordOff) writeU32(out, v);
        for (int v : recOff) writeU32(out, v);
        byte[] a = keyB.toByteArray(), b = wordB.toByteArray(), c = recB.toByteArray();
        out.write(a, 0, a.length);
        out.write(b, 0, b.length);
        out.write(c, 0, c.length);
        return out.toByteArray();
    }

    private static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xFF, y = b[i] & 0xFF;
            if (x != y) return x < y ? -1 : 1;
        }
        return Integer.compare(a.length, b.length);
    }

    private static void writeU32(java.io.ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 24) & 0xFF);
    }
}
