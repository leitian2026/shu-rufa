import com.example.myime.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

// 联想评测:拿评测句子(eval_gold.tsv),按词库切成词,在每个相邻两个词的边界上问:
//   刚上屏前一个词时,联想的「下一个字」和「下一个词」里有没有后一个词?
// 用的是和手机上同一份逻辑(Assoc.nextChars / Assoc.nextWords)。不含「词库补全」和「我自己的接词记录」,那两路和个人习惯有关。
// 用法见 tools/gram/README.md 第 6 步。下面几个常数要和 Engine.kt 里的保持一致:
public class EvalAssoc {
    static final int PRED_CHARS = 1500, PRED_FLOOR = 80, PRED_KEEP = 8;
    static final int WORD_FIRSTS = 4, WORD_POOL = 48, WORD_SHOW = 4;   // 手机上联想里「预测词」最多显示 4 个(MyImeService 里 predictWords(key, 4))
    static final int SHOW_CHARS = 6;                                   // 手机上联想里「预测字」最多显示 6 个(predictNext(key, 6))
    static final int MAX_WORD = 6;

    public static void main(String[] a) throws Exception {
        if (a.length < 3) {
            System.out.println("用法: java EvalAssoc lex.tsv gram.bin eval_gold.tsv [v]");
            return;
        }
        // lex.tsv:文字 \t 词频 \t 拼音(多个读音用 | 隔开);同一个文字取最大词频
        Map<String, Long> lex = new HashMap<>();
        for (String line : Files.readAllLines(Paths.get(a[0]), StandardCharsets.UTF_8)) {
            String[] c = line.split("\t");
            if (c.length < 3) continue;
            long f = Long.parseLong(c[1]);
            lex.merge(c[0], f, Math::max);
        }
        String[] texts = lex.keySet().toArray(new String[0]);
        Arrays.sort(texts);                          // 文字升序 = Engine 里 textKeys 的顺序
        int n = texts.length;
        int[] order = new int[n];
        int[] freqs = new int[n];
        for (int i = 0; i < n; i++) { order[i] = i; freqs[i] = (int) Math.min(Integer.MAX_VALUE, lex.get(texts[i])); }
        // 常用字:单个汉字按词频取前 PRED_CHARS 个
        List<String> hz = new ArrayList<>();
        for (String t : texts) if (t.length() == 1 && t.charAt(0) >= 0x4E00 && t.charAt(0) <= 0x9FFF) hz.add(t);
        hz.sort((x, y) -> Long.compare(lex.get(y), lex.get(x)));
        String[] chars = hz.subList(0, Math.min(PRED_CHARS, hz.size())).toArray(new String[0]);
        GramPack gp = GramPack.open(new File(a[1]));
        boolean verbose = a.length > 3 && a[3].equals("v");

        int bounds = 0, c1 = 0, c3 = 0, c6 = 0, wordCases = 0, w4 = 0, none = 0;
        long t0 = System.nanoTime();
        List<String> miss = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(a[2]), StandardCharsets.UTF_8)) {
            String s = line.split("\t")[0];
            List<String> ws = segment(s, lex);
            for (int i = 0; i + 1 < ws.size(); i++) {
                String key = ws.get(i), next = ws.get(i + 1);
                bounds++;
                List<String> pc = Assoc.nextChars(gp, key, chars, PRED_FLOOR, PRED_KEEP);
                String first = next.substring(0, 1);
                int at = pc.indexOf(first);
                if (at == 0) c1++;
                if (at >= 0 && at < 3) c3++;
                if (at >= 0 && at < SHOW_CHARS) c6++;
                if (pc.isEmpty()) none++;
                if (next.length() >= 2 && next.length() <= 4) {
                    wordCases++;
                    List<String> pw = Assoc.nextWords(gp, key, pc, WORD_FIRSTS, texts, order, texts, freqs, WORD_POOL, WORD_SHOW);
                    if (pw.contains(next)) w4++;
                    else if (verbose) miss.add(s + "  [" + key + "] → " + next + "  (词:" + pw + " 字:" + pc.subList(0, Math.min(SHOW_CHARS, pc.size())) + ")");
                }
            }
        }
        double ms = (System.nanoTime() - t0) / 1e6 / Math.max(1, bounds);
        System.out.println("词边界 " + bounds + " 个(平均每个 " + String.format("%.2f", ms) + " ms,含切词)");
        System.out.println("下一个字:第 1 个命中 " + pct(c1, bounds) + ",前 3 个 " + pct(c3, bounds) + ",前 " + SHOW_CHARS + " 个 " + pct(c6, bounds) + ";完全没有预测 " + pct(none, bounds));
        System.out.println("下一个词(后一个词是 2~4 个字的 " + wordCases + " 个):前 " + WORD_SHOW + " 个命中 " + pct(w4, wordCases));
        for (String m : miss) System.out.println("    x " + m);
    }

    static String pct(int k, int n) { return k + "/" + n + String.format(" (%.1f%%)", n == 0 ? 0.0 : 100.0 * k / n); }

    /** 按词库切词:词数最少,词数一样取词频对数之和大的;词库里没有的字当单字。 */
    static List<String> segment(String s, Map<String, Long> lex) {
        int n = s.length();
        int[] cnt = new int[n + 1];
        double[] sc = new double[n + 1];
        int[] from = new int[n + 1];
        Arrays.fill(cnt, Integer.MAX_VALUE);
        cnt[0] = 0;
        for (int i = 0; i < n; i++) {
            if (cnt[i] == Integer.MAX_VALUE) continue;
            for (int j = i + 1; j <= Math.min(n, i + MAX_WORD); j++) {
                String w = s.substring(i, j);
                Long f = lex.get(w);
                if (f == null && j - i > 1) continue;
                double lf = f == null ? 0.0 : Math.log(1.0 + f);
                int c = cnt[i] + 1;
                double v = sc[i] + lf;
                if (c < cnt[j] || (c == cnt[j] && v > sc[j])) { cnt[j] = c; sc[j] = v; from[j] = i; }
            }
        }
        ArrayList<String> out = new ArrayList<>();
        for (int j = n; j > 0; j = from[j]) out.add(s.substring(from[j], j));
        Collections.reverse(out);
        return out;
    }
}
