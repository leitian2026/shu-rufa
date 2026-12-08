package com.example.myime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * 联想里「用搭配模型预测」的两部分,纯 JDK 代码,可以脱离手机单独测试(见 tools/AssocSelfTest.java、tools/gram/EvalAssoc.java):
 *   nextChars:刚上屏的词后面最可能接的单个字;
 *   nextWords:先取预测出来的前几个字,再在词库里找以它们开头的整词(吃 → 苹果),用搭配分排序。
 * 没有搭配模型时两个都返回空列表。
 */
public final class Assoc {
    private Assoc() {}

    private static final List<String> NONE = Collections.emptyList();

    /**
     * key 后面最可能接的单个字:查「key 末尾 1~2 个字 + 常用字」的搭配字节值,超过 floor 的按值从高到低(同值按常用字顺序)取前 keep 个。
     * chars 是按词频排好的常用字。
     */
    public static List<String> nextChars(GramPack gp, String key, String[] chars, int floor, int keep) {
        if (gp == null || key == null || key.isEmpty() || keep <= 0) return NONE;
        int n = key.length();
        String t1 = key.substring(n - 1);
        String t2 = n >= 2 ? key.substring(n - 2) : null;
        StringBuilder sb = new StringBuilder(8);
        int[] hitIdx = new int[chars.length];
        int[] hitScore = new int[chars.length];
        int hits = 0;
        for (int i = 0; i < chars.length; i++) {
            sb.setLength(0);
            sb.append(t1).append(chars[i]);
            int v = gp.lookup(sb);
            if (t2 != null) {
                sb.setLength(0);
                sb.append(t2).append(chars[i]);
                int v2 = gp.lookup(sb);
                if (v2 > v) v = v2;
            }
            if (v > floor) {
                hitIdx[hits] = i;
                hitScore[hits] = v;
                hits++;
            }
        }
        Integer[] order = new Integer[hits];
        for (int i = 0; i < hits; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> hitScore[a] != hitScore[b] ? hitScore[b] - hitScore[a] : hitIdx[a] - hitIdx[b]);
        List<String> res = new ArrayList<>(Math.min(hits, keep));
        for (int k = 0; k < hits && res.size() < keep; k++) res.add(chars[hitIdx[order[k]]]);
        return res;
    }

    /**
     * key 后面最可能接的整个词(2~4 个字)。
     * firsts 是预测出来的下一个字(按分数从高到低),只用前 useFirsts 个;每个字在词库里只看词频前 pool 个以它开头的 2~4 字词,
     * 用 gp.pairScore(key, 词) 打分(= 末尾 1~2 个字加词开头 1~2 个字查到的最高搭配分,没有搭配 = 0),只留分数 > 0 的,
     * 分数高的在前、同分按词频,去重,最多 max 个。
     * textKeys / textOrder:词库按文字排好序的下标(和 PinyinEngine.followers 用的是同一份)。
     */
    public static List<String> nextWords(GramPack gp, String key, List<String> firsts, int useFirsts,
                                         String[] textKeys, int[] textOrder, String[] texts, int[] freqs,
                                         int pool, int max) {
        if (gp == null || key == null || key.isEmpty() || firsts == null || firsts.isEmpty() || max <= 0 || pool <= 0) return NONE;
        int nf = Math.min(useFirsts, firsts.size());
        ArrayList<String> words = new ArrayList<>();
        ArrayList<Double> scores = new ArrayList<>();
        ArrayList<Integer> freq = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        int[] bestId = new int[pool];
        long[] bestFreq = new long[pool];
        for (int fi = 0; fi < nf; fi++) {
            String first = firsts.get(fi);
            if (first.isEmpty()) continue;
            int lo = lowerBound(textKeys, first);
            int hi = lowerBound(textKeys, first + '\uffff');
            if (hi <= lo) continue;
            int size = 0;
            for (int j = lo; j < hi; j++) {
                int id = textOrder[j];
                int len = texts[id].length();
                if (len < 2 || len > 4) continue;
                long f = freqs[id];
                if (size == pool && f <= bestFreq[pool - 1]) continue;
                int pos = size < pool ? size : pool - 1;
                while (pos > 0 && bestFreq[pos - 1] < f) {
                    bestFreq[pos] = bestFreq[pos - 1];
                    bestId[pos] = bestId[pos - 1];
                    pos--;
                }
                bestFreq[pos] = f;
                bestId[pos] = id;
                if (size < pool) size++;
            }
            for (int k = 0; k < size; k++) {
                String w = texts[bestId[k]];
                if (!seen.add(w)) continue;
                double s = gp.pairScore(key, w);
                if (s > 0) {
                    words.add(w);
                    scores.add(s);
                    freq.add((int) Math.min(Integer.MAX_VALUE, bestFreq[k]));
                }
            }
        }
        int m = words.size();
        Integer[] order = new Integer[m];
        for (int i = 0; i < m; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> {
            int c = Double.compare(scores.get(b), scores.get(a));
            return c != 0 ? c : Integer.compare(freq.get(b), freq.get(a));
        });
        List<String> out = new ArrayList<>(Math.min(m, max));
        for (int k = 0; k < m && out.size() < max; k++) out.add(words.get(order[k]));
        return out;
    }

    /** 第一个 >= target 的下标(keys 已按文字升序排好)。 */
    static int lowerBound(String[] keys, String target) {
        int lo = 0, hi = keys.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (keys[mid].compareTo(target) < 0) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
