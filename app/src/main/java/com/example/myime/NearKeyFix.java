package com.example.myime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 整句里的相邻键容错(0.49.0):输入的拼音本身是合法的(nuhao),但某个字母很可能是按到了相邻的键(i 按成 u)。
 * 做法:把一个字母换成键盘上相邻的键,换完仍能切成完整音节的才算「候选写法」;逐个打分(词库里的整词或整句,
 * 和原写法用同一把尺子),换了以后分数高出一截才采用。手指落点偏向这个键(见 LeanHint)的写法优先试、门槛更低。
 * 只在输入停下来以后试一次(见 MyImeService),而且最多试 tries 个写法,所以不增加每次按键的开销。
 * 本类只管「生成写法 + 比分数 + 定取舍」,打分由调用者给(引擎里查词库 / 整句解码)。纯 JDK,见 tools/NearKeySelfTest.java。
 */
public final class NearKeyFix {
    private NearKeyFix() {}

    /** 给一个写法打分:词库里的整词或整句的对数概率之和(越大越像话);不能打分返回 NaN。 */
    public interface Scorer {
        double score(String variant);

        /**
         * 便宜的粗分(比如只查词库里有没有这个整词),用来给写法排先后:整句解码很贵,最多只给前几个写法打全分,
         * 所以先把「整词都对得上」的排前面。没有粗分(整句)返回 NaN,排在有粗分的后面。默认没有。
         */
        default double quick(String variant) {
            return Double.NaN;
        }
    }

    public static final class Pick {
        public final String variant;   // 改过的写法
        public final int pos;          // 改了第几个字母
        public final boolean leaned;   // 手指在这个字母上确实偏向了这个键
        public final double delta;     // 比原写法高多少分

        Pick(String variant, int pos, boolean leaned, double delta) {
            this.variant = variant;
            this.pos = pos;
            this.leaned = leaned;
            this.delta = delta;
        }
    }

    /** 候选写法:换掉第 pos 个字母。 */
    public static final class Variant {
        public final String text;
        public final int pos;
        public final boolean leaned;

        Variant(String text, int pos, boolean leaned) {
            this.text = text;
            this.pos = pos;
            this.leaned = leaned;
        }
    }

    /**
     * 所有「换一个字母为相邻键、换完仍能切成完整音节」的写法,偏向的排前面(同类里靠后的位置先,
     * 因为刚打的字母更可能没按准)。p 必须全是 a-z。
     */
    public static List<Variant> variants(String p, String leans) {
        List<Variant> lean = new ArrayList<>();
        List<Variant> rest = new ArrayList<>();
        int n = p.length();
        if (n == 0) return rest;
        for (int i = 0; i < n; i++) {
            char c = p.charAt(i);
            if (c < 'a' || c > 'z') return new ArrayList<>();
        }
        boolean useLeans = leans != null && leans.length() == n;
        StringBuilder sb = new StringBuilder(n);
        for (int i = n - 1; i >= 0; i--) {
            char orig = p.charAt(i);
            char want = useLeans ? leans.charAt(i) : ' ';
            String near = Typo.neighbors(orig);
            for (int k = 0; k < near.length(); k++) {
                char c = near.charAt(k);
                sb.setLength(0);
                sb.append(p, 0, i).append(c).append(p, i + 1, n);
                String v = sb.toString();
                if (Syllabary.segment(v) == null) continue;
                (c == want ? lean : rest).add(new Variant(v, i, c == want));
            }
        }
        lean.addAll(rest);
        return lean;
    }

    /**
     * 选一个值得采用的改法,没有返回 null。
     *
     * @param tries      最多给几个写法打分(整句解码比查词贵,这是上限)
     * @param margin     普通写法要比原写法高多少分才采用(对数概率,3.0 约等于 20 倍)
     * @param marginLean 手指确实偏向了这个键的写法,门槛可以低一些
     * @param cancelled  又有新按键了就不再试
     */
    public static Pick choose(String p, String leans, Scorer sc, int tries, double margin, double marginLean,
                              BooleanSupplier cancelled) {
        double ref = sc.score(p);
        if (Double.isNaN(ref)) return null;
        List<Variant> vs = variants(p, leans);
        // 偏向的写法排最前;其余按粗分从高到低(没有粗分的在后面,保持原来的先后)
        if (vs.size() > 1) {
            List<Variant> head = new ArrayList<>();
            List<Variant> withQuick = new ArrayList<>();
            List<Variant> noQuick = new ArrayList<>();
            HashMap<String, Double> q = new HashMap<>();
            for (Variant v : vs) {
                if (v.leaned) {
                    head.add(v);
                    continue;
                }
                double qs = sc.quick(v.text);
                if (Double.isNaN(qs)) {
                    noQuick.add(v);
                } else {
                    q.put(v.text, qs);
                    withQuick.add(v);
                }
            }
            withQuick.sort((x, y) -> Double.compare(q.get(y.text), q.get(x.text)));
            head.addAll(withQuick);
            head.addAll(noQuick);
            vs = head;
        }
        HashSet<String> seen = new HashSet<>();
        HashMap<String, Double> cache = new HashMap<>();
        Pick best = null;
        int tried = 0;
        for (Variant v : vs) {
            if (tried >= tries) break;
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            if (!seen.add(v.text)) continue;
            tried++;
            double s = sc.score(v.text);
            cache.put(v.text, s);
            if (Double.isNaN(s)) continue;
            double d = s - ref;
            if (d < (v.leaned ? marginLean : margin)) continue;
            if (best == null || d > best.delta) best = new Pick(v.text, v.pos, v.leaned, d);
        }
        return best;
    }
}
