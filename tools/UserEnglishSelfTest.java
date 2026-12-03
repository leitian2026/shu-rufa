// 英文用词(UserEnglish)的自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 在工程根目录执行:
//   D=app/src/main/java/com/example/myime
//   javac -encoding UTF-8 -d /tmp/uetest $D/SafeFile.java $D/UserEnglish.java tools/stub/com/example/myime/ErrorHint.java tools/UserEnglishSelfTest.java
//   java -Dstdout.encoding=UTF-8 -cp /tmp/uetest UserEnglishSelfTest
// 覆盖:学词 / 新词要 2 次 / 联想;存盘再读;选词(learn)不做整理、整理在存盘时;
//       词库里没有的词衰减后最低留 1、词库里有的词衰减到 0 就删;搭配同理;超限时才裁、次数低的先走、同次数先留新词;
//       存盘写文件很慢时查询和选词不被挡;写失败标记放回去;清除等存盘写完且不被写回;读旧格式文件。
import com.example.myime.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class UserEnglishSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    static File newFile() throws Exception {
        File dir = Files.createTempDirectory("uetest").toFile();
        return new File(dir, "english.txt");
    }

    /** 学 n 次不相干的词,凑够衰减次数(都是词库里有的词,每个词只学一次,不会影响要观察的词;用 known=true)。 */
    static void filler(UserEnglish u, int n, String tag) {
        for (int i = 0; i < n; i++) u.learn(null, tag + i, true);
    }

    static Set<String> keys(List<Map.Entry<String, Integer>> l) {
        Set<String> s = new TreeSet<>();
        for (Map.Entry<String, Integer> e : l) s.add(e.getKey());
        return s;
    }

    public static void main(String[] a) throws Exception {
        SafeFile.setDurableGapForTest(Long.MAX_VALUE);   // 测试里不要每次都刷盘

        // ---- 基本:学词、新词两次才收、联想、前缀
        {
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            check(u.count() == 0 && u.wordScore("hello") == 0 && !u.hasWord("hello"), "一开始什么都没有");
            u.learn(null, "Hello", true);
            u.learn("hello", "world", true);
            u.learn("hello", "world", true);
            check(u.wordScore("hello") == 1 && u.wordScore("world") == 2, "词库里有的词:每次 +1,按小写记");
            check(u.bigramScore("hello", "world") == 2 && u.bigramScore("hello", "x") == 0, "搭配次数");
            u.learn(null, "Zorbo", false);
            check(!u.hasWord("zorbo") && u.displayOf("zorbo") == null, "词库里没有的新词,第一次只放在待定里");
            u.learn("hello", "Zorbo", false);
            check(u.hasWord("zorbo") && u.wordScore("zorbo") == 2 && "Zorbo".equals(u.displayOf("zorbo")), "第二次收下,记下写法");
            check(u.bigramScore("hello", "zorbo") == 1, "收下的那一次也记搭配");
            check(keys(u.prefixWords("wor")).equals(new TreeSet<>(Arrays.asList("world"))) && u.prefixWords("zzz").isEmpty(), "按前缀找学过的词");
            for (int i = 0; i < 10; i++) u.learn("hello", "w" + i, true);
            List<Map.Entry<String, Integer>> nx = u.nextWords("hello");
            check(nx.size() == 8 && nx.get(0).getKey().equals("world") && nx.get(0).getValue() == 2, "联想最多 8 个,次数高的在前");
            check(u.nextWords("nothing").isEmpty(), "没有记录的前词 → 空");
            u.learn(null, "", true);
            check(u.count() == 13, "空词不记");
        }

        // ---- 存盘再读
        {
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "alpha", true);
            u.learn("alpha", "beta", true);
            u.learn("alpha", "Zorbo", false);
            u.learn("alpha", "Zorbo", false);
            u.saveIfDirty();
            UserEnglish r = new UserEnglish(f);
            check(r.wordScore("alpha") == 1 && r.wordScore("beta") == 1 && r.wordScore("zorbo") == 2, "存盘再读:次数一样");
            check("Zorbo".equals(r.displayOf("zorbo")) && r.displayOf("beta") == null, "存盘再读:新词写法在,词库里的词没有");
            check(r.bigramScore("alpha", "beta") == 1 && r.bigramScore("alpha", "zorbo") == 1, "存盘再读:搭配一样");
            long m = f.lastModified();
            u.saveIfDirty();
            check(f.lastModified() == m, "没有改动不重写文件");
        }

        // ---- 25: 选词不整理,整理在存盘时
        {
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "rare", true);                       // 次数 1
            for (int i = 0; i < 99; i++) u.learn(null, "hot", true);   // 次数 99
            filler(u, 300, "f");                               // 共 400 次学习,超过一轮衰减
            check(u.wordScore("rare") == 1 && u.wordScore("hot") == 99 && u.count() == 302, "学了 400 次,选词时没有衰减(次数不变、词没少)");
            u.saveIfDirty();
            check(!u.hasWord("rare") && u.wordScore("hot") == 74, "存盘时才衰减一轮:99 → 74,词库里的词次数 1 → 0 被删");
        }
        {   // 多轮:没存盘就学了 900 次,存盘时按学习次数补做 3 轮(和以前每 300 次衰减一次等价)
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            for (int i = 0; i < 100; i++) u.learn(null, "hot", true);
            filler(u, 800, "g");
            u.saveIfDirty();
            check(u.wordScore("hot") == 42, "900 次学习后存盘:100 → 75 → 56 → 42(三轮)");
            // 剩下 0 次,再学 299 次不到一轮
            filler(u, 299, "h");
            u.saveIfDirty();
            check(u.wordScore("hot") == 42, "不到 300 次不衰减");
            filler(u, 1, "i");
            u.saveIfDirty();
            check(u.wordScore("hot") == 31, "凑够 300 次又衰减一轮:42 → 31");
        }

        // ---- 26: 词库里没有的词不会被忘掉
        {
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "Zorbo", false);
            u.learn("the", "Zorbo", false);       // 新词 Zorbo,次数 2;「the → zorbo」搭配 1 次
            u.learn(null, "Quux", false);
            u.learn("zorbo", "Quux", false);      // 新词 Quux,次数 2;「zorbo → quux」搭配 1 次
            u.learn(null, "cat", true);
            u.learn(null, "cat", true);           // 词库里的词,次数 2
            u.learn("the", "cat", true);          // 次数 3,搭配 the → cat 1 次
            u.learn("big", "cat", true);          // 次数 4,搭配 big → cat 1 次
            for (int round = 0; round < 12; round++) {   // 12 轮衰减 = 3600 次学习
                filler(u, 300, "r" + round + "_");
                u.saveIfDirty();
            }
            check(u.hasWord("zorbo") && u.hasWord("quux") && u.wordScore("zorbo") >= 1 && "Zorbo".equals(u.displayOf("zorbo")),
                    "词库里没有的词:衰减 12 轮后还在,次数最低 1,写法还在");
            check(!u.hasWord("cat"), "词库里有的词:次数衰减到 0 就删(只影响排序,没有损失)");
            check(u.bigramScore("the", "zorbo") == 1 && u.bigramScore("zorbo", "quux") == 1, "涉及新词的搭配:最低留 1,不会被忘掉");
            check(u.bigramScore("the", "cat") == 0 && u.bigramScore("big", "cat") == 0, "两个都是词库里的词的搭配:衰减到 0 就删");
            check(keys(u.prefixWords("zor")).contains("zorbo"), "忘不掉的词在前缀查询里能找到");
            UserEnglish r = new UserEnglish(f);
            check(r.hasWord("zorbo") && r.bigramScore("the", "zorbo") == 1 && "Quux".equals(r.displayOf("quux")), "存盘再读以后也还在");
            // 新词再被打到,次数照常往上加
            u.learn(null, "zorbo", false);
            check(u.wordScore("zorbo") == 2, "再打一次,次数 1 → 2");
        }

        // ---- 超限:只在超过上限时才裁,次数低的先走,同次数先留新词
        {
            File f = newFile();
            StringBuilder sb = new StringBuilder();
            int N = UserEnglish.MAX_WORDS + 500;
            // 词 i:次数 1 + i % 40;(i / 40) 是偶数的是词库里没有的词(有写法),这样每个次数上新词和词库词都有,能测同分
            for (int i = 0; i < N; i++) {
                sb.append("w\tw").append(String.format("%05d", i)).append('\t').append(1 + i % 40).append('\n');
                if ((i / 40) % 2 == 0) sb.append("d\tw").append(String.format("%05d", i)).append("\tW").append(i).append('\n');
            }
            Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "extra", true);         // 触发一次存盘
            check(u.count() == N + 1, "超过上限,选词时不裁(裁在存盘时)");
            u.saveIfDirty();
            check(u.count() == UserEnglish.MAX_WORDS * 3 / 4, "存盘时裁到上限的 3/4:" + u.count());
            // 对照:同样的排序规则算一遍应该留下谁
            List<String[]> all = new ArrayList<>();   // {词, 次数, 是否新词}
            for (int i = 0; i < N; i++) all.add(new String[] {String.format("w%05d", i), "" + (1 + i % 40), (i / 40) % 2 == 0 ? "1" : "0"});
            all.add(new String[] {"extra", "1", "0"});
            all.sort((x, y) -> {
                int c = Integer.compare(Integer.parseInt(y[1]), Integer.parseInt(x[1]));
                return c != 0 ? c : Integer.compare(Integer.parseInt(y[2]), Integer.parseInt(x[2]));
            });
            int keepN = UserEnglish.MAX_WORDS * 3 / 4;
            int minKeptCount = Integer.parseInt(all.get(keepN - 1)[1]);
            boolean okTop = true, okDrop = true;
            for (int i = 0; i < all.size(); i++) {
                int c = Integer.parseInt(all.get(i)[1]);
                boolean has = u.hasWord(all.get(i)[0]);
                if (c > minKeptCount && !has) okTop = false;          // 次数比分界高的一个都不能丢
                if (c < minKeptCount && has) okDrop = false;          // 次数比分界低的一个都不能留
            }
            check(okTop && okDrop, "次数高的都留着、低的都裁了(分界次数 " + minKeptCount + ")");
            int newAtCut = 0, dictAtCut = 0, newTotalAtCut = 0, dictTotalAtCut = 0;
            for (String[] w : all) {
                if (Integer.parseInt(w[1]) != minKeptCount) continue;
                boolean has = u.hasWord(w[0]);
                if (w[2].equals("1")) { newTotalAtCut++; if (has) newAtCut++; } else { dictTotalAtCut++; if (has) dictAtCut++; }
            }
            check(newTotalAtCut > 0 && dictTotalAtCut > 0 && newAtCut > 0 && (dictAtCut == 0 || newAtCut == newTotalAtCut), "分界次数上同分的:先留词库里没有的词(" + newAtCut + "/" + newTotalAtCut + " 新词留下," + dictAtCut + "/" + dictTotalAtCut + " 词库词留下)");
            boolean dispOk = true, dispGone = true;
            for (int i = 0; i < N; i++) {
                if ((i / 40) % 2 != 0) continue;
                String w = String.format("w%05d", i);
                if (u.hasWord(w) && !("W" + i).equals(u.displayOf(w))) dispOk = false;
                if (!u.hasWord(w) && u.displayOf(w) != null) dispGone = false;
            }
            check(dispOk, "留下的新词写法还在");
            check(dispGone, "被裁掉的词,写法也一起裁掉");
        }
        {   // 搭配超过上限:次数低的先走
            File f = newFile();
            StringBuilder sb = new StringBuilder();
            int rows = 1000, cols = 90;   // 9 万条,超过 8 万
            for (int r = 0; r < rows; r++) for (int c = 0; c < cols; c++) {
                int cnt = (r * cols + c) % 10 == 0 ? 5 : ((r + c) % 3 == 0 ? 2 : 1);
                sb.append("b\tp").append(r).append("\tq").append(c).append('\t').append(cnt).append('\n');
            }
            Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "x", true);
            check(u.bigramCountForTest() == rows * cols, "搭配 9 万条,选词时不裁");
            u.saveIfDirty();
            int left = u.bigramCountForTest();
            check(left <= UserEnglish.MAX_BIGRAMS * 3 / 4 && left > 0, "存盘时裁到上限的 3/4 以内:" + left);
            boolean fives = true;
            for (int r = 0; r < rows && fives; r++) for (int c = 0; c < cols; c++) {
                if ((r * cols + c) % 10 == 0 && u.bigramScore("p" + r, "q" + c) != 5) { fives = false; break; }
            }
            check(fives, "次数高(5)的搭配一条没丢");
            boolean ones = true;
            for (int r = 0; r < 50 && ones; r++) for (int c = 0; c < cols; c++) {
                int cnt = (r * cols + c) % 10 == 0 ? 5 : ((r + c) % 3 == 0 ? 2 : 1);
                if (cnt == 1 && u.bigramScore("p" + r, "q" + c) != 0) { ones = false; break; }
            }
            check(ones, "次数最低(1)的先裁光");
        }

        // ---- 24: 存盘写得很慢时,查询和选词不被挡
        {
            File f = newFile();
            final UserEnglish u = new UserEnglish(f);
            u.learn("a", "b", true);
            u.learn(null, "Zorbo", false);
            u.learn(null, "Zorbo", false);
            final CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);
            UserEnglish.beforeWriteForTest = () -> {
                writing.countDown();
                try { release.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { }
            };
            Thread saver = new Thread(u::saveIfDirty);
            saver.start();
            check(writing.await(5, TimeUnit.SECONDS), "存盘线程已经开始写(卡在写文件那一步)");
            long t0 = System.nanoTime();
            final boolean[] done = {false};
            Thread worker = new Thread(() -> {   // 查询线程每次按键要做的事 + 主线程选词
                u.wordScore("b"); u.bigramScore("a", "b"); u.prefixWords("zo"); u.hasWord("zorbo"); u.displayOf("zorbo");
                u.nextWords("a");
                u.learn("b", "c", true);
                u.learn("b", "NewOne", false);
                u.learn("b", "NewOne", false);
                done[0] = true;
            });
            worker.start();
            worker.join(3000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check(done[0], "存盘写文件被卡住时,查询和选词照常完成(" + ms + " ms)");
            release.countDown();
            saver.join(10000);
            UserEnglish.beforeWriteForTest = null;
            check(!saver.isAlive(), "放开后存盘结束");
            UserEnglish r1 = new UserEnglish(f);
            check(!r1.hasWord("newone") && r1.hasWord("zorbo"), "写出去的是进锁那一刻的内容(之后学的不在里面)");
            u.saveIfDirty();
            UserEnglish r2 = new UserEnglish(f);
            check(r2.hasWord("newone") && r2.wordScore("c") == 1, "写的过程中新学的,下一次存盘写出,没有丢");
        }

        // ---- 写失败:标记放回去,下次还存
        {
            File f = newFile();
            UserEnglish u = new UserEnglish(f);
            u.learn(null, "keep", true);
            UserEnglish.beforeWriteForTest = () -> { throw new RuntimeException("模拟写失败"); };
            u.saveIfDirty();
            UserEnglish.beforeWriteForTest = null;
            check(!f.exists(), "写失败:没有写出文件");
            u.saveIfDirty();
            check(f.exists() && new UserEnglish(f).hasWord("keep"), "写失败后下次存盘会重写,没丢");
        }

        // ---- 清除:等正在写的存盘写完,清除之后不被写回
        {
            File f = newFile();
            final UserEnglish u = new UserEnglish(f);
            u.learn(null, "old", true);
            final CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);
            UserEnglish.beforeWriteForTest = () -> {
                writing.countDown();
                try { release.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { }
            };
            Thread saver = new Thread(u::saveIfDirty);
            saver.start();
            writing.await(5, TimeUnit.SECONDS);
            final boolean[] cleared = {false};
            Thread clr = new Thread(() -> { u.clear(); cleared[0] = true; });
            clr.start();
            clr.join(400);
            check(!cleared[0], "清除要等正在写的存盘写完");
            release.countDown();
            saver.join(10000);
            clr.join(10000);
            UserEnglish.beforeWriteForTest = null;
            check(cleared[0] && !f.exists() && u.count() == 0, "清除之后文件没了、内存也空了");
            u.saveIfDirty();
            check(!f.exists(), "清除之后存盘不会把旧数据写回");
        }

        // ---- 读旧格式 / 坏行
        {
            File f = newFile();
            String old = "w\thello\t5\nw\tbad\tabc\nw\tonly\nd\tzorbo\tZorbo\nw\tzorbo\t2\nb\thello\tzorbo\t3\nb\tx\ty\tnotnum\nb\ta\n";
            Files.write(f.toPath(), old.getBytes(StandardCharsets.UTF_8));
            UserEnglish u = new UserEnglish(f);
            check(u.wordScore("hello") == 5 && u.wordScore("bad") == 0 && !u.hasWord("only"), "老文件(没有 #v1 / #end 行)照常读,坏行跳过");
            check("Zorbo".equals(u.displayOf("zorbo")) && u.bigramScore("hello", "zorbo") == 3 && u.bigramScore("x", "y") == 0, "写法、搭配照常读");
        }

        System.out.println(fails == 0 ? "ALL PASS" : ("FAILED " + fails));
        System.exit(fails == 0 ? 0 : 1);
    }
}
