// 相邻键整句容错(NearKeyFix + SentenceDecoder)的联合自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 打分的做法和 PinyinEngine.nearAlternatives 一致:整词(exactScore)和整句(decodeTop)取高的。
// 用 run_selftests.sh 跑(要和 SentenceSelfTest 一起编译,借用它的 build)。
// 覆盖:nuhao → nihao(整词比两个冷门词的整句高很多);原写法本来就好不改;落点偏向让门槛降低(刚好卡在两个门槛之间);
//       没偏向的普通写法不会被偏向门槛放过;打分只在需要时做(次数有上限)。
import com.example.myime.*;
import java.util.*;

public class NearKeySentenceSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static final String[] DICT = {
        "你好\tni hao\t6000", "怒\tnu\t3500", "好\thao\t12000", "你\tni\t9000",
        "我们\two men\t5000", "我\two\t8000", "们\tmen\t3000",
        "明天\tming tian\t4000", "去\tqu\t9000", "看书\tkan shu\t2000", "看\tkan\t7000", "书\tshu\t4000", "是\tshi\t8000",
        "天\ttian\t6000", "明\tming\t3000",
    };

    public static void main(String[] a) {
        SentenceDecoder dec = SentenceSelfTest.build(DICT);
        Map<String, Integer> idOf = new HashMap<>();
        for (int i = 0; i < DICT.length; i++) {
            String[] c = DICT[i].split("\t");
            idOf.put(c[1].replace(" ", ""), i);   // 同音只留最后一个,够用
        }
        final int[] scored = {0};
        NearKeyFix.Scorer sc = new NearKeyFix.Scorer() {
            @Override public double quick(String v) {
                Integer id = idOf.get(v);
                return id == null ? Double.NaN : dec.exactScore(id, null, null);
            }
            @Override public double score(String v) {
            scored[0]++;
            double best = Double.NaN;
            Integer id = idOf.get(v);
            if (id != null) best = dec.exactScore(id, null, null);
            if (v.length() >= 5) {
                SentenceDecoder.Result r = dec.decode(v, null, null, null);
                if (r != null && r.letters == v.length() && (Double.isNaN(best) || r.score > best)) best = r.score;
            }
            return best;
            }
        };
        double ref = sc.score("nuhao");
        double alt = sc.score("nihao");
        check(!Double.isNaN(ref) && !Double.isNaN(alt), "nuhao / nihao 都能打分 " + ref + " / " + alt);
        double d = alt - ref;
        check(d > 0, "nihao 比 nuhao 高 " + d);

        NearKeyFix.Pick p1 = NearKeyFix.choose("nuhao", null, sc, 6, d - 0.2, d - 0.2, null);
        check(p1 != null && p1.variant.equals("nihao"), "门槛略低于差距 → 采用 nihao");
        check(NearKeyFix.choose("nuhao", null, sc, 6, d + 0.2, d + 0.2, null) == null, "门槛略高于差距 → 不采用");
        // 偏向:普通门槛高于差距、偏向门槛低于差距
        String lean = " i   ";
        NearKeyFix.Pick p2 = NearKeyFix.choose("nuhao", lean, sc, 6, d + 0.5, d - 0.5, null);
        check(p2 != null && p2.leaned && p2.variant.equals("nihao"), "手指偏向 i → 用较低的门槛采用");
        check(NearKeyFix.choose("nuhao", "    p", sc, 6, d + 0.5, d - 0.5, null) == null, "偏向在别处:nihao 仍按普通门槛 → 不采用");
        // 原写法本来就好:看是 → 看书(是比书常见),不改
        double r1 = sc.score("womenmingtianqukanshi");
        check(!Double.isNaN(r1), "整句能打分 " + r1);
        check(NearKeyFix.choose("womenmingtianqukanshi", null, sc, 6, 5.0, 3.0, null) == null, "原来就是更常见的写法 → 不改(引擎的门槛 5.0 / 3.0)");
        // 打分次数上限
        scored[0] = 0;
        NearKeyFix.choose("womenmingtianqukanshi", null, sc, 6, 4.0, 2.5, null);
        check(scored[0] <= 7, "最多 6 个写法 + 原写法 实际 " + scored[0]);
        // 偏向的写法被优先打分:tries=1 时只试偏向的那个
        NearKeyFix.Pick p3 = NearKeyFix.choose("nuhao", lean, sc, 1, d + 0.5, d - 0.5, null);
        check(p3 != null && p3.variant.equals("nihao"), "tries=1:偏向的写法排第一,先试它");
        // 没有偏向时:整词对得上的写法靠粗分排前面,tries=2 也能试到 nihao
        NearKeyFix.Pick p4 = NearKeyFix.choose("nuhao", null, sc, 2, d - 0.2, d - 0.2, null);
        check(p4 != null && p4.variant.equals("nihao"), "粗分让整词写法先试:tries=2 也找到 nihao");
        System.out.println(fails == 0 ? "ALL PASS" : ("FAILED " + fails));
        if (fails != 0) System.exit(1);
    }
}
