// 手指落点提示 / 个人触点偏移 / 相邻键整句容错 的自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 在工程根目录执行:
//   javac -encoding UTF-8 -d /tmp/nearkey app/src/main/java/com/example/myime/{Syllabary,Typo,LeanHint,TouchBias,NearKeyFix}.java tools/NearKeySelfTest.java
//   java -Dstdout.encoding=UTF-8 -cp /tmp/nearkey NearKeySelfTest
// 覆盖:Typo 带落点偏向时偏向的键先试;偏向对不上长度就忽略;LeanHint 适用判断;
//       TouchBias 攒够样本才挪、方向对、限幅、存取、格式坏了不抛、重置、偏向判断;
//       NearKeyFix 写法都合法且只差一个字母、偏向的排前、门槛(普通 / 偏向)、最多试几个、可取消、原写法没法打分就不改。
import com.example.myime.*;
import java.util.*;

public class NearKeySelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static String blank(int n) { StringBuilder sb = new StringBuilder(); for (int i = 0; i < n; i++) sb.append(' '); return sb.toString(); }
    static String leanAt(int n, int pos, char c) { StringBuilder sb = new StringBuilder(blank(n)); sb.setCharAt(pos, c); return sb.toString(); }

    public static void main(String[] a) {
        // ---- Typo 带偏向
        // womwn:n 在 m 右边,w 误成 m?  这里 w(4 位)本意 e... 用 womwn → women:第 3 个字母 w 换成 e(w 和 e 相邻)
        List<String> plain = Typo.variants("womwn", 60);
        List<String> lean = Typo.variants("womwn", 60, leanAt(5, 3, 'e'));
        check(lean.contains("women"), "womwn 偏向 e → women");
        check(lean.indexOf("women") <= plain.indexOf("women"), "有偏向时 women 不会排得更靠后 " + plain.indexOf("women") + " vs " + lean.indexOf("women"));
        check(Typo.variants("womwn", 60, "abc").equals(plain), "偏向长度对不上 → 当没有");
        check(Typo.variants("womwn", 60, null).equals(plain), "偏向 null = 原来的结果");
        // 偏向的位置不在出错位置附近也能试到:xianzzi? 用「nihaoo」之外的例子:nuhao 本身合法,出错位置 = 末尾,偏向在第 2 个字母
        List<String> far = Typo.variants("nuhao", 60, leanAt(5, 1, 'i'));
        check(far.contains("nihao"), "偏向的位置离末尾远也能试到 nuhao → nihao " + far);
        // 偏向给的不是相邻键或等于原字母:忽略,不出奇怪结果
        boolean ok = true;
        for (String v : Typo.variants("nihoa", 60, leanAt(5, 0, 'n'))) if (Syllabary.validPrefixLen(v) != v.length()) ok = false;
        check(ok, "偏向等于原字母时不产生非法写法");

        // ---- LeanHint
        LeanHint h = new LeanHint("nuhao", "  i  ".replace("  i  ", " i   ").substring(0, 5));
        check(h.fits("nuhao"), "LeanHint 适用同一串");
        check(!h.fits("nuhaoo"), "LeanHint 不适用别的串");
        check(!h.fits(null), "LeanHint null");
        check(h.any(), "LeanHint any 有偏向");
        check(!new LeanHint("ab", "  ").any(), "LeanHint any 全空");
        check(!new LeanHint("abc", "  ").fits("abc"), "LeanHint 长度不一致不适用");

        // ---- TouchBias
        TouchBias b = new TouchBias();
        check(b.shiftX(0, 100f) == 0f && b.shiftY(0, 100f) == 0f, "没样本不挪");
        for (int i = 0; i < TouchBias.MIN_SAMPLES - 1; i++) b.learn(0, 0.1f, 0.2f);
        check(!b.active(0) && b.shiftY(0, 100f) == 0f, "样本不够不挪");
        b.learn(0, 0.1f, 0.2f);
        check(b.active(0), "攒够样本开始挪");
        check(Math.abs(b.shiftY(0, 100f) - (-15f)) < 0.01f, "纵向偏 +0.2 被限到 0.15,往回挪 -15 像素 " + b.shiftY(0, 100f));
        check(Math.abs(b.shiftX(0, 100f) - (-10f)) < 0.5f, "横向偏 +0.1,往回挪约 -10 像素 " + b.shiftX(0, 100f));
        check(!b.active(1) && !b.active(2), "别的区不受影响");
        TouchBias b2 = new TouchBias();
        for (int i = 0; i < 40; i++) b2.learn(1, -0.05f, 0.05f);
        check(b2.shiftX(1, 80f) > 3.9f && b2.shiftX(1, 80f) < 4.1f, "左偏 -0.05,往右挪约 +4 像素 " + b2.shiftX(1, 80f));
        // 偏移超过半个键的忽略
        TouchBias b3 = new TouchBias();
        for (int i = 0; i < 40; i++) b3.learn(2, 0.9f, 0f);
        check(!b3.active(2), "超过半个键的样本不算");
        // 存取
        TouchBias b4 = new TouchBias();
        b4.decode(b2.encode());
        check(Math.abs(b4.shiftX(1, 80f) - b2.shiftX(1, 80f)) < 0.001f && b4.active(1), "存取一致");
        check(!b4.dirty(), "读回来不算有变化");
        for (String bad : new String[]{"", "x", "1,2;3,4", "a,b,c;d,e,f;g,h,i", "NaN,0,5;0,0,0;0,0,0", null}) {
            TouchBias t = new TouchBias();
            t.decode(bad);
            check(!t.active(0) && !t.active(1) && !t.active(2), "坏数据不抛、保持全零: " + bad);
        }
        b2.clearDirty();
        b2.reset();
        check(b2.dirty() && !b2.active(1) && b2.shiftX(1, 80f) == 0f, "重置");
        // 区
        check(TouchBias.zoneOf(0f, 900f) == 0 && TouchBias.zoneOf(450f, 900f) == 1 && TouchBias.zoneOf(899f, 900f) == 2, "三个区");
        check(TouchBias.zoneOf(-5f, 900f) == 0 && TouchBias.zoneOf(5000f, 900f) == 2, "区的边界夹住");
        // 按错的反馈 nudge:本来要按的键在左边 → 手指落在右边 → dx 加,落点往左挪
        TouchBias nb = new TouchBias();
        for (int i = 0; i < TouchBias.MIN_SAMPLES; i++) nb.learn(1, 0f, 0f);   // 攒够样本,偏移是 0
        check(nb.shiftX(1, 100f) == 0f && nb.shiftY(1, 100f) == 0f, "nudge 前不挪");
        nb.clearDirty();
        nb.nudge(1, TouchBias.LEAN_LEFT);
        check(nb.dirty(), "nudge 后有变化要存");
        check(Math.abs(nb.shiftX(1, 100f) - (-1f)) < 0.001f, "本来要按左边:落点往左挪 1% " + nb.shiftX(1, 100f));
        nb.nudge(1, TouchBias.LEAN_RIGHT);
        nb.nudge(1, TouchBias.LEAN_RIGHT);
        check(Math.abs(nb.shiftX(1, 100f) - 1f) < 0.001f, "再往右两次:落点往右挪 1% " + nb.shiftX(1, 100f));
        nb.nudge(1, TouchBias.LEAN_UP);
        check(Math.abs(nb.shiftY(1, 100f) - (-1f)) < 0.001f, "本来要按上边:落点往上挪 1% " + nb.shiftY(1, 100f));
        nb.nudge(1, TouchBias.LEAN_DOWN);
        nb.nudge(1, TouchBias.LEAN_DOWN);
        check(Math.abs(nb.shiftY(1, 100f) - 1f) < 0.001f, "再往下两次:落点往下挪 1% " + nb.shiftY(1, 100f));
        nb.clearDirty();
        nb.nudge(1, TouchBias.LEAN_NONE);
        check(!nb.dirty(), "没有方向:什么也不做");
        TouchBias nc = new TouchBias();
        for (int i = 0; i < 100; i++) nc.nudge(2, TouchBias.LEAN_UP);
        check(!nc.active(2), "只有 nudge、没有样本:这个区不会提前开始挪");
        TouchBias nd = new TouchBias();
        for (int i = 0; i < TouchBias.MIN_SAMPLES; i++) nd.learn(0, 0f, 0f);
        for (int i = 0; i < 100; i++) nd.nudge(0, TouchBias.LEAN_UP);
        check(Math.abs(nd.shiftY(0, 100f) - (-15f)) < 0.01f, "反复 nudge 受 15% 限制 " + nd.shiftY(0, 100f));
        TouchBias ne = new TouchBias();
        ne.decode(nd.encode());
        check(Math.abs(ne.shiftY(0, 100f) - nd.shiftY(0, 100f)) < 0.001f, "nudge 的结果能存取");
        // 偏向
        check(TouchBias.leanOf(0.1f, 0.1f, 0.3f) == TouchBias.LEAN_NONE, "中间不算偏向");
        check(TouchBias.leanOf(-0.4f, 0.1f, 0.3f) == TouchBias.LEAN_LEFT, "偏左");
        check(TouchBias.leanOf(0.4f, -0.1f, 0.3f) == TouchBias.LEAN_RIGHT, "偏右");
        check(TouchBias.leanOf(0.1f, -0.45f, 0.3f) == TouchBias.LEAN_UP, "偏上");
        check(TouchBias.leanOf(0.1f, 0.45f, 0.3f) == TouchBias.LEAN_DOWN, "偏下");
        check(TouchBias.leanOf(0.35f, 0.45f, 0.3f) == TouchBias.LEAN_DOWN, "横竖都偏取偏得多的");

        // ---- NearKeyFix
        List<NearKeyFix.Variant> vs = NearKeyFix.variants("nuhao", null);
        boolean allOk = true, oneDiff = true;
        for (NearKeyFix.Variant v : vs) {
            if (Syllabary.segment(v.text) == null) allOk = false;
            int d = 0;
            for (int i = 0; i < 5; i++) if (v.text.charAt(i) != "nuhao".charAt(i)) d++;
            if (d != 1) oneDiff = false;
        }
        check(!vs.isEmpty() && allOk, "写法都能切成完整音节 " + vs.size());
        check(oneDiff, "每个写法只差一个字母");
        boolean hasNihao = false;
        for (NearKeyFix.Variant v : vs) if (v.text.equals("nihao")) hasNihao = true;
        check(hasNihao, "nuhao 的写法里有 nihao");
        List<NearKeyFix.Variant> vl = NearKeyFix.variants("nuhao", leanAt(5, 1, 'i'));
        check(!vl.isEmpty() && vl.get(0).text.equals("nihao") && vl.get(0).leaned, "偏向的写法排第一");
        check(NearKeyFix.variants("nu hao", null).isEmpty() && NearKeyFix.variants("", null).isEmpty(), "非字母 / 空串没有写法");

        // 假打分:nihao 比 nuhao 高 5 分
        final int[] calls = {0};
        NearKeyFix.Scorer sc = v -> { calls[0]++; return v.equals("nihao") ? -8.0 : (v.equals("nuhao") ? -13.0 : -20.0); };
        NearKeyFix.Pick pk = NearKeyFix.choose("nuhao", null, sc, 10, 4.0, 2.0, null);
        check(pk != null && pk.variant.equals("nihao") && pk.pos == 1 && Math.abs(pk.delta - 5.0) < 1e-9, "高出 5 分 ≥ 门槛 4 → 采用 nihao");
        check(pk != null && !pk.leaned, "没偏向 → leaned=false");
        check(NearKeyFix.choose("nuhao", null, sc, 10, 6.0, 2.0, null) == null, "门槛 6 > 5 → 不采用");
        NearKeyFix.Pick pl = NearKeyFix.choose("nuhao", leanAt(5, 1, 'i'), sc, 10, 6.0, 2.0, null);
        check(pl != null && pl.leaned && pl.variant.equals("nihao"), "偏向的写法门槛低(2)→ 采用");
        check(NearKeyFix.choose("nuhao", leanAt(5, 4, 'p'), sc, 10, 6.0, 2.0, null) == null, "偏向在别的位置:nihao 不是偏向写法,门槛仍是 6");
        // 最多试几个
        calls[0] = 0;
        NearKeyFix.choose("nuhao", null, v -> { calls[0]++; return -20.0; }, 3, 4.0, 2.0, null);
        check(calls[0] <= 4, "最多试 3 个写法(外加原写法一次) 实际 " + calls[0]);
        // 原写法没法打分
        check(NearKeyFix.choose("nuhao", null, v -> v.equals("nuhao") ? Double.NaN : 0.0, 10, 4.0, 2.0, null) == null, "原写法没法打分不改");
        // 取消
        check(NearKeyFix.choose("nuhao", null, sc, 10, 4.0, 2.0, () -> true) == null, "已取消不试");
        // 打分里有 NaN 的写法被跳过
        NearKeyFix.Pick pn = NearKeyFix.choose("nuhao", null, v -> v.equals("nihao") ? -8.0 : (v.equals("nuhao") ? -13.0 : Double.NaN), 10, 4.0, 2.0, null);
        check(pn != null && pn.variant.equals("nihao"), "别的写法打不了分不影响好的");
        // 多个都达标取分最高的
        NearKeyFix.Pick pm = NearKeyFix.choose("nuhao", null, v -> v.equals("nuhao") ? -13.0 : (v.equals("nihao") ? -5.0 : (v.equals("nuhai") ? -9.0 : -30.0)), 20, 3.0, 2.0, null);
        check(pm != null && pm.variant.equals("nihao"), "都达标取分最高 " + (pm == null ? "null" : pm.variant));

        // 随机串:不抛异常,写法都合法
        Random rnd = new Random(11);
        String abc = "abcdefghijklmnopqrstuvwxyz";
        boolean safe = true;
        for (int i = 0; i < 500; i++) {
            int len = 4 + rnd.nextInt(16);
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < len; k++) sb.append(abc.charAt(rnd.nextInt(26)));
            try {
                for (NearKeyFix.Variant v : NearKeyFix.variants(sb.toString(), null)) if (Syllabary.segment(v.text) == null) safe = false;
            } catch (RuntimeException e) { safe = false; }
        }
        check(safe, "随机 500 串:不抛、写法都合法");

        System.out.println(fails == 0 ? "ALL PASS" : ("FAILED " + fails));
        if (fails != 0) System.exit(1);
    }
}
