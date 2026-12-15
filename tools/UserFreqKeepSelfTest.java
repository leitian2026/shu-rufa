// UserFreq 清理时「选过不止一次的优先保留」的自测:不需要 Android,JDK 17+ 即可。
// 在工程根目录执行:
//   D=app/src/main/java/com/example/myime
//   javac -encoding UTF-8 -d /tmp/ufktest $D/Syllabary.java $D/SafeFile.java $D/LearnShare.java $D/UserFreq.java $D/UserChain.java \
//         $D/UserWords.java $D/UserChars.java $D/Fuzzy.java tools/stub/com/example/myime/ErrorHint.java tools/UserFreqKeepSelfTest.java
//   java -Dstdout.encoding=UTF-8 -cp /tmp/ufktest UserFreqKeepSelfTest
// 覆盖:超过 2 万个词时,选过两次的词留下、只选过一次的(包括比它新的)先被清;配对跟着词走(拼音和笔画前缀);
//       全是「不止一次」时回到按最近选的留;次数随存盘重读还在;存盘里的 C 行不影响 T / P / W 行;
//       多机同步导出的行里没有 C;合并进来的行不带次数;清除学习数据连次数一起清;0.11 以前按次数存的旧文件迁移后常选的词受保护。
import com.example.myime.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class UserFreqKeepSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static File dir;
    static int n = 0;
    static File tmp(String name) { return new File(dir, (n++) + "_" + name); }
    static String read(File f) throws IOException { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }
    static final int CAP = 20_000;   // 和 UserFreq.MAX_ENTRIES 一致

    public static void main(String[] a) throws Exception {
        dir = Files.createTempDirectory("ufktest").toFile();

        // ---- 常选的词不被一批只选过一次的新词挤掉
        File f1 = tmp("a.txt");
        UserFreq u = new UserFreq(f1);
        u.learn("hao", "好");
        u.learn("hao", "好");        // 选过两次
        u.learn("huai", "坏");        // 只选过一次,而且和「好」一样老
        for (int i = 0; i < CAP; i++) u.learn("z" + (i % 97), "字" + i);   // 之后 2 万个只选一次的新词,都比「好」新
        u.saveIfDirty();             // 超过上限:整理
        check(u.count() == CAP * 3 / 4, "整理后留 3/4 = " + CAP * 3 / 4 + ",实际 " + u.count());
        check(u.textStamp("好") != 0 && u.pairStamp("hao", "好") != 0, "选过两次的 好:词和配对都还在");
        check(u.textStamp("坏") == 0 && u.pairStamp("huai", "坏") == 0, "只选过一次、同样老的 坏:被清掉");
        check(u.textStamp("字0") == 0 && u.textStamp("字" + (CAP - 1)) != 0, "只选过一次的:最老的清掉、最新的还在");
        long rk = UserFreq.rank(u, "hao", "好", u.recent("hao"), 0L);
        check(rk != 0, "好 的排序键不是 0(没掉回按词频排)");

        // ---- 存盘重读:次数还在,再来一批新词也留着
        String raw = read(f1);
        check(raw.contains("C\t好\t2\n"), "存盘里有 C 行(好 = 2 次)");
        check(!raw.contains("C\t坏"), "只选过一次的不写 C 行");
        UserFreq u2 = new UserFreq(f1);
        check(u2.textStamp("好") != 0 && u2.count() == CAP * 3 / 4, "重读后词数一致");
        for (int i = 0; i < CAP; i++) u2.learn("y" + (i % 89), "新" + i);
        u2.saveIfDirty();
        check(u2.textStamp("好") != 0 && u2.pairStamp("hao", "好") != 0, "重读后再来 2 万个新词,好 还在(次数是存盘读回来的)");
        u2.learn("hao", "好");
        u2.learn("hao", "好");
        check(Arrays.asList(u2.recent("hao")).contains("好"), "好 的最近窗口还在");

        // ---- 全都是「不止一次」:回到按最近选的留
        File f2 = tmp("b.txt");
        UserFreq all2 = new UserFreq(f2);
        for (int i = 0; i < CAP + 1; i++) {
            all2.learn("q", "甲" + i);
            all2.learn("q", "甲" + i);
        }
        all2.saveIfDirty();
        check(all2.count() == CAP * 3 / 4, "全是两次:留 3/4");
        check(all2.textStamp("甲0") == 0 && all2.textStamp("甲" + CAP) != 0, "全是两次:最老的清掉,最新的留下");

        // ---- 笔画前缀配对:常选的字的每个前缀配对都留着
        File f3 = tmp("c.txt");
        UserFreq st = new UserFreq(f3);
        st.learnPrefixes("hshshshs", "且", 2);
        st.learnPrefixes("hshshshs", "且", 2);   // 选两次
        st.learnPrefixes("pnpnpnpn", "丑", 2);   // 选一次,一样老
        for (int i = 0; i < 12_000; i++) {
            // 12000 个只选一次的字 × 7 个前缀 = 84000 条配对,超过 8 万
            String code = "z" + Integer.toString(i, 5).replace('0', 'h').replace('1', 's').replace('2', 'p').replace('3', 'n').replace('4', 'z');
            while (code.length() < 8) code = code + "h";
            st.learnPrefixes(code, "字" + i, 2);
        }
        st.saveIfDirty();
        boolean allPrefix = true;
        for (int len = 2; len <= 8; len++) if (st.pairStamp("hshshshs".substring(0, len), "且") == 0) allPrefix = false;
        check(allPrefix, "选过两次的 且:2~8 笔的前缀配对都在");
        boolean lostOnce = true;
        for (int len = 2; len <= 8; len++) if (st.pairStamp("pnpnpnpn".substring(0, len), "丑") != 0) lostOnce = false;
        check(lostOnce, "只选过一次、同样老的 丑:配对被清掉");

        // ---- 同步导出里没有 C 行;合并进来的不带次数
        StringWriter sw = new StringWriter();
        u.exportShared(sw);
        check(!sw.toString().contains("\nC\t") && !sw.toString().startsWith("C\t"), "多机同步导出没有 C 行");
        List<String> rows = new ArrayList<>();
        rows.add("T\t别机的词\t5000");
        rows.add("C\t好\t7");
        UserFreq m = new UserFreq(tmp("m.txt"));
        check(m.mergeRows(rows, 10_000_000L) == 1 && m.textStamp("别机的词") == 5000, "合并:T 行照收,C 行(不该出现)被跳过");
        m.saveIfDirty();
        check(!read(new File(dir, (n - 1) + "_m.txt")).contains("C\t"), "合并进来的词没有次数记录");

        // ---- 清除学习数据:次数一起清
        u.clear();
        check(u.count() == 0 && !f1.exists(), "清除后没有词、文件也删了");
        u.learn("hao", "好");
        u.saveIfDirty();
        check(!read(f1).contains("C\t"), "清除后重新学:没有残留的次数");

        // ---- 0.11 以前按次数存的旧文件:迁移后常选的词受保护
        File f4 = tmp("old.txt");
        SafeFile.write(f4, w -> {
            w.write("t\t常用\t5\n");
            w.write("t\t偶尔\t1\n");
            w.write("p\tchang yong\t常用\t5\n".replace("chang yong", "cy"));
            w.write("p\tou\t偶尔\t1\n");
        });
        UserFreq old = new UserFreq(f4);
        old.hasLearned();
        for (int i = 0; i < CAP; i++) old.learn("w" + (i % 71), "后来" + i);
        old.saveIfDirty();
        check(old.textStamp("常用") != 0, "旧文件里次数 5 的词:迁移后在 2 万个新词之后还在");
        check(old.textStamp("偶尔") == 0, "旧文件里次数 1 的词:照常被清");

        System.out.println(fails == 0 ? "ALL PASS" : (fails + " FAILED"));
        System.exit(fails == 0 ? 0 : 1);
    }
}
