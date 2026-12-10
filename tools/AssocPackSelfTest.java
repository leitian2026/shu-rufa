// 联想小表(AssocPack)的自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 在工程根目录执行:
//   javac -encoding UTF-8 -d /tmp/apst app/src/main/java/com/example/myime/AssocPack.java tools/AssocPackSelfTest.java
//   java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/apst AssocPackSelfTest
// 覆盖:精确查找、查不到退到末 2 字 / 末 1 字、全局补满、去重、数量上限、空上文、打包后读回、坏数据被拒绝、重复键被拒绝。
import com.example.myime.AssocPack;
import java.util.*;

public class AssocPackSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    public static void main(String[] args) throws Exception {
        List<AssocPack.Entry> es = new ArrayList<>();
        es.add(new AssocPack.Entry("", new String[]{"的", "了", "我", "是", "在", "你", "不", "有", "和", "这", "就", "也"}, "的一我不了这是在"));
        es.add(new AssocPack.Entry("吃", new String[]{"饭", "东西", "了", "过", "什么"}, "饭东了过什"));
        es.add(new AssocPack.Entry("手机", new String[]{"号码", "上", "里", "的", "壳"}, "号上里的壳"));
        es.add(new AssocPack.Entry("我们", new String[]{"的", "在", "都"}, "的在都"));
        es.add(new AssocPack.Entry("天气", new String[]{"预报", "很", "不错"}, "预很不"));
        byte[] data = AssocPack.build(es);
        AssocPack p = AssocPack.open(data);

        check(p.size() == 5, "条数 → " + p.size());
        check(p.nextWords("吃", 4).equals(Arrays.asList("饭", "东西", "了", "过")), "精确查找,最多 max 个 → " + p.nextWords("吃", 4));
        check(p.nextChars("吃", 3).equals(Arrays.asList("饭", "东", "了")), "下一个字 → " + p.nextChars("吃", 3));
        check(p.nextWords("手机", 5).equals(Arrays.asList("号码", "上", "里", "的", "壳")), "两个字的上文词");
        check(p.nextWords("苹果手机", 2).equals(Arrays.asList("号码", "上")), "整词查不到:退到末 2 字 手机 → " + p.nextWords("苹果手机", 2));
        check(p.nextWords("好吃", 2).equals(Arrays.asList("饭", "东西")), "末 2 字也没有:退到末 1 字 吃 → " + p.nextWords("好吃", 2));
        check(p.nextWords("龘", 3).equals(Arrays.asList("的", "了", "我")), "都查不到:用全局最常用的 → " + p.nextWords("龘", 3));
        check(p.nextWords("", 2).equals(Arrays.asList("的", "了")), "空上文 = 全局");
        List<String> fill = p.nextWords("吃", 8);
        check(fill.size() == 8 && fill.subList(0, 5).equals(Arrays.asList("饭", "东西", "了", "过", "什么")) && fill.subList(5, 8).equals(Arrays.asList("的", "我", "是")),
              "自己的不够数,用全局的补满(并且去掉重复的 了) → " + fill);
        check(new HashSet<>(fill).size() == fill.size(), "补满后没有重复");
        List<String> cf = p.nextChars("天气", 8);
        check(cf.subList(0, 3).equals(Arrays.asList("预", "很", "不")) && new HashSet<>(cf).size() == cf.size() && cf.size() == 8, "字也一样补满去重 → " + cf);
        check(p.nextWords("吃", 0).isEmpty(), "max = 0 → 空");
        check(p.nextWords(null, 2).equals(Arrays.asList("的", "了")), "null 上文不出错");

        // 没有「空上文」那一条时,查不到就是空
        AssocPack q = AssocPack.open(AssocPack.build(Arrays.asList(new AssocPack.Entry("吃", new String[]{"饭"}, "饭"))));
        check(q.nextWords("龘", 3).isEmpty() && q.nextWords("吃", 3).equals(Collections.singletonList("饭")), "没有全局条目时不补");

        // 数量上限:最多 12 个词、8 个字;基本平面以外的字丢掉
        String[] many = new String[20];
        for (int i = 0; i < many.length; i++) many[i] = "词" + i;
        AssocPack r = AssocPack.open(AssocPack.build(Collections.singletonList(new AssocPack.Entry("甲", many, "一二三四五六七八九十\uD83D\uDE00"))));
        check(r.nextWords("甲", 99).size() == 12 && r.nextChars("甲", 99).size() == 8, "存的数量有上限(12 个词、8 个字)");

        // 坏数据被拒绝
        byte[] bad = data.clone(); bad[0] = 'X';
        check(throwsOpen(bad), "魔数不对被拒绝");
        check(throwsOpen(Arrays.copyOf(data, data.length - 1)), "少一个字节被拒绝");
        check(throwsOpen(Arrays.copyOf(data, 20)), "太短被拒绝");
        byte[] ver = data.clone(); ver[8] = 9;
        check(throwsOpen(ver), "版本不支持被拒绝");
        byte[] off = data.clone(); off[32 + 4] = (byte) 0xFF; off[32 + 5] = (byte) 0xFF;   // 第一个键偏移被改大
        check(throwsOpen(off), "偏移表被改坏被拒绝");
        boolean dup = false;
        try { AssocPack.build(Arrays.asList(new AssocPack.Entry("甲", new String[]{"乙"}, "乙"), new AssocPack.Entry("甲", new String[]{"丙"}, "丙"))); }
        catch (IllegalArgumentException e) { dup = true; }
        check(dup, "重复的上文词被拒绝");

        System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILED");
        if (fails != 0) System.exit(1);
    }

    static boolean throwsOpen(byte[] b) {
        try { AssocPack.open(b); return false; } catch (java.io.IOException e) { return true; }
    }
}
