// 英文补全选词池(EnglishPool)的自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 在工程根目录执行:
//   D=app/src/main/java/com/example/myime
//   javac -encoding UTF-8 -d /tmp/eptest $D/EnglishPool.java tools/EnglishPoolSelfTest.java
//   java -Dstdout.encoding=UTF-8 -cp /tmp/eptest EnglishPoolSelfTest
// 覆盖:和「以前的做法」(对区间里每个词查联想表 + PriorityQueue)逐项对比,随机几千组,结果完全一样
//       (含同分、后继词不在区间里 / 不在词表里、同一个后继词出现两次、没有上一个词、池子很小);
//       查询过期时中途返回 null;不过期时不返回 null;区间为空;速度对比(只打印,不判断)。
import com.example.myime.*;
import java.util.*;

public class EnglishPoolSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    /** 以前的做法,原样搬过来当对照:每个词查一次联想表,PriorityQueue<Long> 选前 pool 个。返回得分从高到低。 */
    static long[] reference(String[] keys, int[] ids, int[] freqs, int lo, int hi, String[] succ, int pool) {
        HashMap<String, Integer> rank = new HashMap<>();
        if (succ != null) for (int i = 0; i < succ.length; i++) rank.put(succ[i], i);
        boolean useRank = !rank.isEmpty();
        PriorityQueue<Long> heap = new PriorityQueue<>();
        for (int j = lo; j < hi; j++) {
            int s = freqs[ids[j]];
            if (useRank) {
                Integer r = rank.get(keys[j]);
                if (r != null) s += 700 - 90 * r;
            }
            long key = ((long) s << 32) | (long) ids[j];
            if (heap.size() < pool || key > heap.peek()) {
                heap.add(key);
                if (heap.size() > pool) heap.poll();
            }
        }
        long[] out = new long[heap.size()];
        int i = out.length;
        while (!heap.isEmpty()) out[--i] = heap.poll();
        return out;
    }

    static int lowerBound(String[] keys, String target) {
        int lo = 0, hi = keys.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (keys[mid].compareTo(target) < 0) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    static class Vocab {
        String[] lowerById; int[] freqs; int[] ids; String[] keys; HashMap<String, Integer> exact = new HashMap<>();
        Vocab(Random rnd, int n, String alpha, int maxLen, int freqRange) {
            LinkedHashSet<String> set = new LinkedHashSet<>();
            int guard = 0;
            while (set.size() < n && guard++ < n * 50) {
                int len = 1 + rnd.nextInt(maxLen);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < len; i++) sb.append(alpha.charAt(rnd.nextInt(alpha.length())));
                set.add(sb.toString());
            }
            lowerById = set.toArray(new String[0]);
            freqs = new int[lowerById.length];
            for (int i = 0; i < freqs.length; i++) freqs[i] = rnd.nextInt(freqRange);
            Integer[] ord = new Integer[lowerById.length];
            for (int i = 0; i < ord.length; i++) ord[i] = i;
            Arrays.sort(ord, (a, b) -> lowerById[a].compareTo(lowerById[b]));
            ids = new int[ord.length]; keys = new String[ord.length];
            for (int i = 0; i < ord.length; i++) { ids[i] = ord[i]; keys[i] = lowerById[ord[i]]; }
            for (int i = 0; i < lowerById.length; i++) exact.put(lowerById[i], i);
        }
    }

    public static void main(String[] a) {
        Random rnd = new Random(20260312);

        // ---- 随机对比
        int trials = 0, same = 0, withSucc = 0, succInRange = 0;
        for (int round = 0; round < 6000; round++) {
            int n = 1 + rnd.nextInt(400);
            Vocab v = new Vocab(rnd, n, "abcd", 6, round % 3 == 0 ? 6 : 3000);   // 小频率范围制造大量同分
            int plen = rnd.nextInt(4);
            StringBuilder pb = new StringBuilder();
            for (int i = 0; i < plen; i++) pb.append("abcd".charAt(rnd.nextInt(4)));
            String prefix = pb.toString();
            int lo = lowerBound(v.keys, prefix), hi = lowerBound(v.keys, prefix + '\uffff');
            String[] succ = null;
            if (rnd.nextInt(5) != 0) {
                int ns = rnd.nextInt(26);
                succ = new String[ns];
                for (int i = 0; i < ns; i++) {
                    int t = rnd.nextInt(10);
                    if (t == 0) succ[i] = "zzz" + rnd.nextInt(5);                       // 不在词表里
                    else if (t == 1 && i > 0) succ[i] = succ[rnd.nextInt(i)];          // 同一个词出现两次
                    else succ[i] = v.lowerById[rnd.nextInt(v.lowerById.length)];       // 可能在区间里,也可能不在
                }
            }
            int pool = (round % 4 == 0) ? 5 : 40;
            long[] want = reference(v.keys, v.ids, v.freqs, lo, hi, succ, pool);
            long[] got = EnglishPool.pick(v.keys, v.ids, v.freqs, v.lowerById, v.exact, lo, hi, prefix, succ, pool, null);
            trials++;
            if (succ != null && succ.length > 0) {
                withSucc++;
                for (String w : succ) if (w.startsWith(prefix) && v.exact.containsKey(w)) { succInRange++; break; }
            }
            if (got != null && Arrays.equals(want, got)) same++;
            else if (fails < 3) { System.out.println("不一致 round=" + round + " prefix=" + prefix + " want=" + Arrays.toString(want) + " got=" + Arrays.toString(got)); fails++; }
        }
        check(same == trials, "随机 " + trials + " 组,选出的前 pool 个(含得分和顺序)和以前的做法完全一样");
        check(withSucc > 3000 && succInRange > 1500, "其中有后继词的 " + withSucc + " 组、后继词落在区间里的 " + succInRange + " 组(覆盖得够)");

        // ---- 区间为空 / 没有上一个词
        Vocab v0 = new Vocab(new Random(1), 50, "abc", 4, 100);
        long[] none = EnglishPool.pick(v0.keys, v0.ids, v0.freqs, v0.lowerById, v0.exact, 5, 5, "q", new String[] {"abc"}, 40, null);
        check(none != null && none.length == 0, "区间为空 → 空结果");
        long[] nosucc = EnglishPool.pick(v0.keys, v0.ids, v0.freqs, v0.lowerById, v0.exact, 0, v0.keys.length, "", null, 40, null);
        check(nosucc != null && nosucc.length == Math.min(40, v0.keys.length), "没有上一个词(null)也能选");

        // ---- 过期
        Vocab big = new Vocab(new Random(2), 6000, "abcdefgh", 7, 1000);
        final int[] asked = {0};
        long[] cancelled = EnglishPool.pick(big.keys, big.ids, big.freqs, big.lowerById, big.exact, 0, big.keys.length, "", null, 40,
                () -> { asked[0]++; return true; });
        check(cancelled == null && asked[0] == 1, "过期 → 扫第一批就放弃,返回 null(问了 " + asked[0] + " 次)");
        asked[0] = 0;
        long[] lateCancel = EnglishPool.pick(big.keys, big.ids, big.freqs, big.lowerById, big.exact, 0, big.keys.length, "", null, 40,
                () -> ++asked[0] >= 3);
        check(lateCancel == null && asked[0] == 3, "扫了两批之后过期 → 第三次询问时放弃");
        asked[0] = 0;
        long[] fine = EnglishPool.pick(big.keys, big.ids, big.freqs, big.lowerById, big.exact, 0, big.keys.length, "", null, 40,
                () -> { asked[0]++; return false; });
        check(fine != null && fine.length == 40 && asked[0] == (big.keys.length + 1023) / 1024, "没过期 → 正常返回,每 1024 个词问一次(" + asked[0] + " 次)");

        // ---- 速度(只打印)
        int N = 150_000;
        Vocab huge = new Vocab(new Random(3), N, "abcdefghijklmnopqrstuvwxyz", 9, 4000);
        String[] succ = new String[20];
        for (int i = 0; i < succ.length; i++) succ[i] = huge.lowerById[new Random(i + 7).nextInt(N)];
        String[] prefixes = {"s", "c", "a", "pr", "th"};
        long tOld = 0, tNew = 0; int sink = 0;
        for (int rep = 0; rep < 40; rep++) {
            for (String p : prefixes) {
                int lo = lowerBound(huge.keys, p), hi = lowerBound(huge.keys, p + '\uffff');
                // 让后继词落在区间里:取区间里的词当后继
                String[] s2 = new String[20];
                for (int i = 0; i < 20; i++) s2[i] = hi > lo ? huge.keys[lo + (int) ((long) i * (hi - lo) / 20)] : succ[i];
                long t0 = System.nanoTime();
                long[] x = reference(huge.keys, huge.ids, huge.freqs, lo, hi, s2, 40);
                long t1 = System.nanoTime();
                long[] y = EnglishPool.pick(huge.keys, huge.ids, huge.freqs, huge.lowerById, huge.exact, lo, hi, p, s2, 40, null);
                long t2 = System.nanoTime();
                sink += x.length + y.length;
                if (rep >= 10) { tOld += t1 - t0; tNew += t2 - t1; }
            }
        }
        System.out.printf("速度(只打印,电脑 JIT 热身后,%d 词的词表,前缀 s/c/a/pr/th,每次 20 个后继词):以前 %.2f ms/次,现在 %.2f ms/次%n",
                N, tOld / 1e6 / (30 * prefixes.length), tNew / 1e6 / (30 * prefixes.length));
        if (sink < 0) System.out.println();

        System.out.println(fails == 0 ? "ALL PASS" : ("FAILED " + fails));
        System.exit(fails == 0 ? 0 : 1);
    }
}
