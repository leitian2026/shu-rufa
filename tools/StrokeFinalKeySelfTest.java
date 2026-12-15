// 笔画页最终排序(StrokeRank.finalKey + UserFreq.learnPrefixes / isExplicit)的自测:不需要 Android,JDK 17+ 即可。
// 在工程根目录执行:
//   D=app/src/main/java/com/example/myime
//   javac -encoding UTF-8 -d /tmp/sfktest $D/Syllabary.java $D/SafeFile.java $D/LearnShare.java $D/UserFreq.java $D/UserChain.java \
//         $D/UserWords.java $D/UserChars.java $D/Fuzzy.java $D/StrokeRank.java tools/stub/com/example/myime/ErrorHint.java tools/StrokeFinalKeySelfTest.java
//   java -Dstdout.encoding=UTF-8 -cp /tmp/sfktest StrokeFinalKeySelfTest
// 覆盖:「十」被在更长笔画下选的字(土、工)顶掉的复现(笔画码照 App 字表:十 hs,工 hsh,土 hsh,王 hhsh);
//       前缀只记配对不进窗口;亲手选的永远最前;写完的字排在前缀带过来的字前面;生僻的写完的字不抢位;
//       没学过时的顺序和 key() 完全一致;键不溢出。
import com.example.myime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class StrokeFinalKeySelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static final class C {
        final String text, code; final int sf;
        C(String text, String code, int sf) { this.text = text; this.code = code; this.sf = sf; }
    }
    static final C SHI = new C("十", "hs", 6500), GONG = new C("工", "hsh", 6500), TU = new C("土", "hsh", 5500),
            WANG = new C("王", "hhsh", 5500), RARE = new C("乂", "hs", 0);

    /** 模拟 StrokeEngine.search 的排序:typed = 已经打的笔画。 */
    static List<String> order(UserFreq u, String typed, C... cands) {
        String[] win = u == null ? null : u.recent(typed);
        List<C> l = new ArrayList<>();
        for (C c : cands) if (c.code.startsWith(typed)) l.add(c);
        Map<String, Long> k = new HashMap<>();
        for (C c : l) {
            long r = u == null ? 0L : UserFreq.rank(u, typed, c.text, win, 0L);
            k.put(c.text, StrokeRank.finalKey(r, c.sf, 0, false, c.code.length() == typed.length(), c.code.length()));
        }
        l.sort((a, b) -> Long.compare(k.get(b.text), k.get(a.text)));
        List<String> out = new ArrayList<>();
        for (C c : l) out.add(c.text);
        return out;
    }
    static UserFreq fresh() throws IOException {
        File f = Files.createTempFile("sfk", ".txt").toFile();
        f.delete();
        return new UserFreq(f);
    }

    public static void main(String[] a) throws Exception {
        // ---- 没学过:正好写完的常用字(十)在前,再按字频
        check(order(null, "hs", SHI, GONG, TU).equals(List.of("十", "工", "土")), "没学过:十(写完了) > 工 > 土(字频)");
        check(order(fresh(), "hs", SHI, GONG, TU).equals(List.of("十", "工", "土")), "学习记录是空的:同上");

        // ---- 用户的情形:先在 hs 下选十,之后在 hsh 下反复选土、工
        UserFreq u = fresh();
        u.learnPrefixes("hs", "十", 2);
        check(order(u, "hs", SHI, GONG, TU).get(0).equals("十"), "在 hs 下选了十:十第一");
        u.learnPrefixes("hsh", "土", 2);
        check(order(u, "hs", SHI, GONG, TU).get(0).equals("十"), "之后在 hsh 下选了土:hs 下十还是第一(以前这里土会排到十前面)");
        u.learnPrefixes("hsh", "工", 2);
        u.learnPrefixes("hsh", "土", 2);
        u.learnPrefixes("hsh", "土", 2);
        u.learnPrefixes("hshs", "土", 2);   // 更长的串也一样
        check(order(u, "hs", SHI, GONG, TU).equals(List.of("十", "土", "工")), "反复在更长笔画下选土、工:hs 下 十 > 土 > 工(土选得更近更多)");
        check(Arrays.equals(u.recent("hs"), new String[] {"十"}), "hs 的最近选择窗口里只有亲手在 hs 下选的十");
        check(u.pairStamp("hs", "土") != 0 && u.pairStamp("hs", "工") != 0, "前缀配对还在(少打几笔仍能把选过的字排前面)");
        check(order(u, "hsh", SHI, GONG, TU).get(0).equals("土"), "hsh 下:土(亲手选过,最近)第一");

        // ---- 从没在 hs 下选过十:写完的十仍然排在前缀带过来的字前面
        UserFreq v = fresh();
        v.learnPrefixes("hsh", "土", 2);
        v.learnPrefixes("hsh", "土", 2);
        check(order(v, "hs", SHI, GONG, TU).equals(List.of("十", "土", "工")), "没选过十:hs 下 十(写完,没选过) > 土(前缀带来) > 工(没选过)");

        // ---- 亲手在 hs 下选了土:土第一
        UserFreq w = fresh();
        w.learnPrefixes("hs", "十", 2);
        w.learnPrefixes("hs", "土", 2);
        check(order(w, "hs", SHI, GONG, TU).equals(List.of("土", "十", "工")), "亲手在 hs 下选了土:土 > 十 > 工");

        // ---- 选过十(别处)但不是在 hs 下:仍属「写完的字、选过的」档,排在前缀带来的字前面
        UserFreq x = fresh();
        x.learn("zz", "十");     // 随便一个别的编码下选过
        x.learnPrefixes("hsh", "土", 2);
        check(order(x, "hs", SHI, GONG, TU).equals(List.of("十", "土", "工")), "十在别的编码下选过:hs 下仍排在土前面");

        // ---- 生僻的写完的字不抢位
        UserFreq y = fresh();
        y.learnPrefixes("hsh", "土", 2);
        check(order(y, "hs", RARE, GONG, TU, SHI).equals(List.of("十", "土", "工", "乂")), "没字频的写完的字(乂)排最后,不压过前缀带来的土");
        check(order(null, "hs", RARE, GONG, TU, SHI).equals(List.of("十", "工", "土", "乂")), "没学过时 乂 同样最后");

        // ---- 更长的前缀
        UserFreq z = fresh();
        z.learnPrefixes("hhsh", "王", 2);
        check(z.recent("hhsh") != null && z.recent("hhsh").length == 1 && z.recent("hhsh")[0].equals("王"), "全长进窗口");
        check(z.recent("hh") == null && z.recent("hhs") == null, "前缀 hh / hhs 的窗口是空的");
        check(z.pairStamp("hh", "王") != 0 && z.pairStamp("hhs", "王") != 0 && z.pairStamp("hhsh", "王") != 0, "各前缀配对都记了");
        check(order(z, "hh", WANG, SHI).get(0).equals("王"), "打 hh:王(前缀带来的)排最前(没有别的候选)");
        UserFreq z2 = fresh();
        z2.learnPrefixes("h", "一", 2);   // 1 笔:比 minLen 短,只记全长
        check(z2.recent("h") != null && z2.recent("h").length == 1, "只打 1 笔选字:记全长(进窗口)");

        // ---- isExplicit
        UserFreq e = fresh();
        e.learnPrefixes("hs", "十", 2);
        e.learnPrefixes("hsh", "土", 2);
        long r1 = UserFreq.rank(e, "hs", "十", e.recent("hs"), 0L);
        long r2 = UserFreq.rank(e, "hs", "土", e.recent("hs"), 0L);
        long r3 = UserFreq.rank(e, "hs", "工", e.recent("hs"), 0L);
        check(UserFreq.isExplicit(r1) && !UserFreq.isExplicit(r2) && r3 == 0L && !UserFreq.isExplicit(r3), "isExplicit:十 是,土(前缀)不是,没选过的 0 不是");
        e.learn("q", "字");
        check(!UserFreq.isExplicit(UserFreq.rank(e, "hs", "字", e.recent("hs"), 0L)), "别的编码下选过的不是");

        // ---- 没学过时:同一档里的次序和 key() 完全一致(随机对比)
        Random rnd = new Random(11);
        int bad = 0, total = 0;
        for (int i = 0; i < 200_000; i++) {
            int sf1 = rnd.nextInt(4) == 0 ? rnd.nextInt(2) : rnd.nextInt(100_000), tf1 = rnd.nextInt(3) == 0 ? rnd.nextInt(2) : rnd.nextInt(50_000);
            int sf2 = rnd.nextInt(4) == 0 ? rnd.nextInt(2) : rnd.nextInt(100_000), tf2 = rnd.nextInt(3) == 0 ? rnd.nextInt(2) : rnd.nextInt(50_000);
            boolean trad = rnd.nextBoolean(), ex1 = rnd.nextBoolean(), ex2 = rnd.nextBoolean();
            int l1 = 1 + rnd.nextInt(30), l2 = 1 + rnd.nextInt(30);
            boolean c1 = sf1 > 1 || tf1 > 1, c2 = sf2 > 1 || tf2 > 1;
            boolean g3a = ex1 && c1, g3b = ex2 && c2;
            if (g3a != g3b) continue;   // 不在同一档(3 档 vs 1 档)不比
            long k1 = StrokeRank.key(sf1, tf1, trad, ex1, l1), k2 = StrokeRank.key(sf2, tf2, trad, ex2, l2);
            long f1 = StrokeRank.finalKey(0L, sf1, tf1, trad, ex1, l1), f2 = StrokeRank.finalKey(0L, sf2, tf2, trad, ex2, l2);
            total++;
            if (Long.signum(Long.compare(k1, k2)) != Long.signum(Long.compare(f1, f2))) bad++;
        }
        check(bad == 0 && total > 100_000, "同一档里:finalKey 的大小次序和 key() 完全一致(" + total + " 对随机比较)");

        // ---- 档位次序和边界
        long explicit = StrokeRank.finalKey(rankOf(4, 1, 5), 0, 0, false, false, 9);
        long exactLearned = StrokeRank.finalKey(rankOf(4, 0, 5), 0, 0, false, true, 2);
        long exactCommon = StrokeRank.finalKey(0L, 9000, 0, false, true, 2);
        long prefixLearned = StrokeRank.finalKey(rankOf(4, 0, 5), 0, 0, false, false, 9);
        long rest = StrokeRank.finalKey(0L, 9000, 0, false, false, 9);
        long restMax = StrokeRank.finalKey(0L, Integer.MAX_VALUE, Integer.MAX_VALUE, false, false, 1);
        check(explicit > exactLearned && exactLearned > exactCommon && exactCommon > prefixLearned && prefixLearned > rest, "档位:亲手选 > 写完选过 > 写完常用 > 前缀带来 > 其余");
        check(restMax > 0 && explicit > 0 && restMax < prefixLearned, "键为正数、不溢出,且字频再大的未学过的字也压不过选过的");
        long best = StrokeRank.finalKey(rankOf(4, 7, (1L << 42) - 1), 0, 0, false, true, 1);
        check(best > 0, "最大的学习键也不溢出");

        System.out.println(fails == 0 ? "ALL PASS" : (fails + " FAILED"));
        System.exit(fails == 0 ? 0 : 1);
    }

    /** 造一个 rank() 形状的键:档位(4=配对)、窗口次数、时间。 */
    static long rankOf(long tier, long cnt, long ts) { return (tier << 45) | (cnt << 42) | ts; }
}
