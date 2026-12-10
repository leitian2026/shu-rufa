import com.example.myime.AssocPack;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

// 联想小表评测:拿评测句子(eval_gold.tsv)按词库切词,在每个相邻两个词的边界上问:
// 刚上屏前一个词时,联想的「下一个词」「下一个字」里有没有后一个词 / 它的首字?
// 用的就是手机上读的那份 assoc.bin(含查不到上文时的退回和补满)。基线是不看上文、直接给全局最常用的。
// 用法:
//   javac -encoding UTF-8 -d /tmp/eap app/src/main/java/com/example/myime/AssocPack.java tools/assoc/EvalAssocPack.java
//   java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/eap EvalAssocPack lex.tsv app/src/main/assets/assoc.bin tools/gram/eval_gold.tsv
public class EvalAssocPack {
    public static void main(String[] a) throws Exception {
        if (a.length < 3) { System.out.println("用法: java EvalAssocPack lex.tsv assoc.bin eval_gold.tsv"); return; }
        Map<String, Long> lex = new HashMap<>();
        for (String line : Files.readAllLines(Paths.get(a[0]), StandardCharsets.UTF_8)) {
            String[] c = line.split("\t");
            if (c.length < 3) continue;
            lex.merge(c[0], Long.parseLong(c[1]), Math::max);
        }
        AssocPack p = AssocPack.open(Files.readAllBytes(Paths.get(a[1])));
        List<String> gw = p.nextWords("", 6), gc = p.nextChars("", 6);
        int n = 0, w4 = 0, w6 = 0, c1 = 0, c3 = 0, c6 = 0, bw6 = 0, bc6 = 0;
        long t0 = System.nanoTime();
        for (String line : Files.readAllLines(Paths.get(a[2]), StandardCharsets.UTF_8)) {
            List<String> ws = segment(line.split("\t")[0], lex);
            for (int i = 0; i + 1 < ws.size(); i++) {
                String key = ws.get(i), next = ws.get(i + 1);
                n++;
                List<String> pw = p.nextWords(key, 6), pc = p.nextChars(key, 6);
                int at = pw.indexOf(next);
                if (at >= 0 && at < 4) w4++;
                if (at >= 0) w6++;
                int ci = pc.indexOf(next.substring(0, 1));
                if (ci == 0) c1++;
                if (ci >= 0 && ci < 3) c3++;
                if (ci >= 0) c6++;
                if (gw.contains(next)) bw6++;
                if (gc.contains(next.substring(0, 1))) bc6++;
            }
        }
        double us = (System.nanoTime() - t0) / 1e3 / Math.max(1, n);
        System.out.println("词边界 " + n + " 个(每个含切词和查表平均 " + String.format("%.1f", us) + " µs)");
        System.out.println("下一个词  前 4 个 " + pct(w4, n) + "  前 6 个 " + pct(w6, n) + "     基线(全局最常用 6 个词) " + pct(bw6, n));
        System.out.println("下一个字  第 1 个 " + pct(c1, n) + "  前 3 个 " + pct(c3, n) + "  前 6 个 " + pct(c6, n) + "     基线(全局最常用 6 个字) " + pct(bc6, n));
    }

    static String pct(int k, int n) { return k + "/" + n + String.format(" (%.1f%%)", n == 0 ? 0.0 : 100.0 * k / n); }

    /** 按词库切词:词数最少,词数一样取词频对数之和大的;词库里没有的字当单字。 */
    static List<String> segment(String s, Map<String, Long> lex) {
        int n = s.length();
        int[] cnt = new int[n + 1], from = new int[n + 1];
        double[] sc = new double[n + 1];
        Arrays.fill(cnt, Integer.MAX_VALUE);
        cnt[0] = 0;
        for (int i = 0; i < n; i++) {
            if (cnt[i] == Integer.MAX_VALUE) continue;
            for (int j = i + 1; j <= Math.min(n, i + 6); j++) {
                Long f = lex.get(s.substring(i, j));
                if (f == null && j - i > 1) continue;
                int c = cnt[i] + 1;
                double v = sc[i] + (f == null ? 0.0 : Math.log(1.0 + f));
                if (c < cnt[j] || (c == cnt[j] && v > sc[j])) { cnt[j] = c; sc[j] = v; from[j] = i; }
            }
        }
        ArrayList<String> out = new ArrayList<>();
        for (int j = n; j > 0; j = from[j]) out.add(s.substring(from[j], j));
        Collections.reverse(out);
        return out;
    }
}
