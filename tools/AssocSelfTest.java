// 联想预测(Assoc:下一个字 / 下一个词)的自测:不需要 Android,电脑上有 JDK 17+ 即可运行。
// 在工程根目录执行:
//   javac -encoding UTF-8 -d /tmp/assoctest app/src/main/java/com/example/myime/{GramPack,Assoc}.java tools/AssocSelfTest.java
//   java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/assoctest AssocSelfTest
// 覆盖:下一个字按搭配值排序和下限、没有搭配模型返回空、下一个词只在预测出的字里找并按搭配分排序、
//       同分按词频、只留有搭配的词、数量上限、去重、字数范围(2~4)、边界情况。
import com.example.myime.Assoc;
import com.example.myime.GramPack;
import java.util.*;

public class AssocSelfTest {
    static int fails = 0;
    static void check(boolean ok, String name) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) fails++; }

    public static void main(String[] args) throws Exception {
        Map<String, Integer> raw = new HashMap<>();
        raw.put("吃饭", 170000);   // 字节值 170 → 搭配分 17.0 - 8.0 = 9.0
        raw.put("吃苹", 150000);   // 7.0
        raw.put("吃惊", 130000);   // 5.0
        raw.put("吃香", 70000);    // 低于下限(80)的 = 0
        GramPack gp = GramPack.wrap(GramPack.build(raw));
        String[] chars = {"我", "饭", "苹", "惊", "香"};

        List<String> c = Assoc.nextChars(gp, "吃", chars, 80, 8);
        check(c.equals(Arrays.asList("饭", "苹", "惊")), "下一个字按搭配值从高到低,低于下限的不要 → " + c);
        c = Assoc.nextChars(gp, "吃", chars, 140, 8);
        check(c.equals(Arrays.asList("饭", "苹")), "提高下限只剩更高的 → " + c);
        c = Assoc.nextChars(gp, "吃", chars, 80, 2);
        check(c.equals(Arrays.asList("饭", "苹")), "最多 keep 个 → " + c);
        check(Assoc.nextChars(null, "吃", chars, 80, 8).isEmpty(), "没有搭配模型 = 空");
        check(Assoc.nextChars(gp, "", chars, 80, 8).isEmpty(), "空词 = 空");
        check(Assoc.nextChars(gp, "喝", chars, 80, 8).isEmpty(), "没有任何搭配的词 = 空");

        // 词库(按文字排好序)
        String[] texts = {"饭店", "苹果", "苹安", "惊人", "香蕉", "吃饭", "苹", "苹果手机号"};
        int[] freqs = {4000, 5000, 9000, 3000, 8000, 7000, 6000, 100};
        Integer[] ord = new Integer[texts.length];
        for (int i = 0; i < ord.length; i++) ord[i] = i;
        Arrays.sort(ord, Comparator.comparing(i -> texts[i]));
        String[] keys = new String[texts.length];
        int[] order = new int[texts.length];
        for (int i = 0; i < ord.length; i++) { order[i] = ord[i]; keys[i] = texts[ord[i]]; }

        List<String> firsts = Assoc.nextChars(gp, "吃", chars, 80, 8);
        List<String> w = Assoc.nextWords(gp, "吃", firsts, 4, keys, order, texts, freqs, 48, 6);
        check(w.equals(Arrays.asList("饭店", "苹安", "苹果", "惊人")),
              "下一个词:饭店(9.0) 在前;苹安/苹果 同分(7.0)按词频;惊人(5.0);香蕉的首字不在预测里;单字和超过 4 字的不要 → " + w);
        check(Assoc.nextWords(gp, "吃", firsts, 1, keys, order, texts, freqs, 48, 6).equals(Collections.singletonList("饭店")),
              "只用前 1 个预测字 → 只有 饭 开头的词");
        check(Assoc.nextWords(gp, "吃", firsts, 4, keys, order, texts, freqs, 48, 2).equals(Arrays.asList("饭店", "苹安")), "最多 max 个");
        check(Assoc.nextWords(gp, "吃", firsts, 4, keys, order, texts, freqs, 1, 6).equals(Arrays.asList("饭店", "苹安", "惊人")),
              "每个字只看词频前 pool 个:苹 只剩词频最高的 苹安");
        check(Assoc.nextWords(null, "吃", firsts, 4, keys, order, texts, freqs, 48, 6).isEmpty(), "没有搭配模型 = 空");
        check(Assoc.nextWords(gp, "吃", Collections.emptyList(), 4, keys, order, texts, freqs, 48, 6).isEmpty(), "没有预测字 = 空");
        check(Assoc.nextWords(gp, "吃", Arrays.asList("香"), 4, keys, order, texts, freqs, 48, 6).isEmpty(), "词有但没有搭配 = 空(香蕉 的搭配分 0)");
        check(Assoc.nextWords(gp, "吃", Arrays.asList("饭", "饭"), 4, keys, order, texts, freqs, 48, 6).equals(Collections.singletonList("饭店")), "重复的预测字不会重复出词");
        check(Assoc.nextWords(gp, "吃", Arrays.asList("没"), 4, keys, order, texts, freqs, 48, 6).isEmpty(), "词库里没有以它开头的词 = 空");

        System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILED");
        if (fails != 0) System.exit(1);
    }
}
