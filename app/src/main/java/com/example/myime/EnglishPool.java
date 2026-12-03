package com.example.myime;

import java.util.Arrays;
import java.util.HashMap;

/**
 * 英文补全的第一步:在「以输入为前缀」的那一段词表里,选出得分最高的一批(得分 = 词频 + 上一个词的联想加分)。
 * 纯 JDK 代码(不依赖 Android),可以脱离手机单独测试(见 tools/EnglishPoolSelfTest.java)。
 *
 * 联想加分只有上一个词的后继词(十几二十个)才有。以前对前缀区间里的每个词都去联想表查一次哈希,
 * 短前缀的区间有几千到几万个词,每次按键都要查这么多次;现在区间里只按词频选,
 * 再单独处理那十几二十个后继词(查它们在不在区间里、加上加分),选出的这一批和以前一样。
 * 选择用的是一个 long 数组做的小根堆(得分 << 32 | 词的编号),不再给每个入堆的 key 装一个 Long 对象。
 */
public final class EnglishPool {
    /** 查询是否已过期(又来了新按键)。 */
    public interface Stale {
        boolean stale();
    }

    /** 联想加分:第 i 个后继词加 BOOST_BASE - BOOST_STEP * i(越常见越多)。 */
    public static final int BOOST_BASE = 700;
    public static final int BOOST_STEP = 90;

    private EnglishPool() {
    }

    /**
     * @param keys    按小写写法排好序的词(lowerById 按 ids 排的结果)
     * @param ids     排好的顺序:keys[j] 对应的词编号
     * @param freqs   按词编号的词频
     * @param lowerById 按词编号的小写写法
     * @param exact   小写写法 -> 词编号
     * @param lo,hi   前缀区间在 keys 里的位置 [lo, hi)
     * @param prefix  输入(小写),后继词必须以它开头才算在区间里
     * @param succ    上一个词的后继词(小写,越常见越靠前);没有上一个词传 null
     * @param pool    最多选多少个
     * @return 得分最高的至多 pool 个,每个是 (得分 << 32 | 词编号),得分从高到低(同分编号大的在前);
     *         中途发现查询过期返回 null(每扫 1024 个词问一次)
     */
    public static long[] pick(String[] keys, int[] ids, int[] freqs, String[] lowerById, HashMap<String, Integer> exact,
                              int lo, int hi, String prefix, String[] succ, int pool, Stale stale) {
        // 在区间里的后继词和它们的加分(最多 succ.length 个)
        int ns = 0;
        int[] sid = null;
        int[] sboost = null;
        if (succ != null && succ.length > 0) {
            sid = new int[succ.length];
            sboost = new int[succ.length];
            for (int i = 0; i < succ.length; i++) {
                String w = succ[i];
                if (!w.startsWith(prefix)) continue;
                Integer id = exact.get(w);
                if (id == null) continue;
                int boost = BOOST_BASE - BOOST_STEP * i;
                int at = -1;
                for (int k = 0; k < ns; k++) {
                    if (sid[k] == id) {
                        at = k;
                        break;
                    }
                }
                if (at >= 0) {
                    sboost[at] = boost;   // 同一个词出现两次:后面的覆盖前面的(和以前建联想表的规矩一样)
                } else {
                    sid[ns] = id;
                    sboost[ns] = boost;
                    ns++;
                }
            }
        }

        // 区间里只按词频选 pool + ns 个(后继词最多占 ns 个位置,剩下的至少有 pool 个是非后继词里词频最高的)
        int cap = pool + ns;
        long[] heap = new long[cap];   // 小根堆
        int size = 0;
        for (int j = lo; j < hi; j++) {
            if (((j - lo) & 1023) == 0 && stale != null && stale.stale()) return null;
            int id = ids[j];
            long key = ((long) freqs[id] << 32) | id;
            if (size < cap) {
                int i = size++;
                while (i > 0) {
                    int parent = (i - 1) >>> 1;
                    if (heap[parent] <= key) break;
                    heap[i] = heap[parent];
                    i = parent;
                }
                heap[i] = key;
            } else if (key > heap[0]) {
                int i = 0;
                int half = size >>> 1;
                while (i < half) {
                    int child = 2 * i + 1;
                    int right = child + 1;
                    if (right < size && heap[right] < heap[child]) child = right;
                    if (key <= heap[child]) break;
                    heap[i] = heap[child];
                    i = child;
                }
                heap[i] = key;
            }
        }

        // 去掉堆里的后继词(它们按「词频 + 加分」重新算),再把后继词带着加分放进来
        long[] all = new long[size + ns];
        int n = 0;
        for (int i = 0; i < size; i++) {
            int id = (int) (heap[i] & 0xFFFFFFFFL);
            boolean isSucc = false;
            for (int k = 0; k < ns; k++) {
                if (sid[k] == id) {
                    isSucc = true;
                    break;
                }
            }
            if (!isSucc) all[n++] = heap[i];
        }
        for (int k = 0; k < ns; k++) {
            all[n++] = ((long) (freqs[sid[k]] + sboost[k]) << 32) | sid[k];
        }
        Arrays.sort(all, 0, n);
        int m = Math.min(pool, n);
        long[] out = new long[m];
        for (int i = 0; i < m; i++) out[i] = all[n - 1 - i];
        return out;
    }
}
