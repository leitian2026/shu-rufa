// 把 tools/assoc/make_assoc.py 生成的 TSV(每行:上文词 TAB 下一个词(空格隔开) TAB 下一个字)打包成 assoc.bin。
// 在工程根目录执行:
//   javac -encoding UTF-8 -d /tmp/ap app/src/main/java/com/example/myime/AssocPack.java tools/BuildAssocPack.java
//   java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/ap BuildAssocPack assoc.tsv app/src/main/assets/assoc.bin
import com.example.myime.AssocPack;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class BuildAssocPack {
    public static void main(String[] a) throws Exception {
        if (a.length < 2) {
            System.out.println("用法: java BuildAssocPack assoc.tsv assoc.bin");
            return;
        }
        List<AssocPack.Entry> es = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(a[0]), StandardCharsets.UTF_8)) {
            String[] c = line.split("\t", -1);
            if (c.length < 3) continue;
            String[] ws = c[1].isEmpty() ? new String[0] : c[1].split(" ");
            es.add(new AssocPack.Entry(c[0], ws, c[2]));
        }
        byte[] data = AssocPack.build(es);
        Files.write(Paths.get(a[1]), data);
        AssocPack p = AssocPack.open(data);
        System.out.println("写出 " + a[1] + "," + data.length + " 字节,读回 " + p.size() + " 条");
        for (String k : new String[]{"", "我们", "今天", "吃", "手机", "天气"}) {
            System.out.println("  " + (k.isEmpty() ? "(全局)" : k) + " → 词 " + p.nextWords(k, 8) + "  字 " + p.nextChars(k, 8));
        }
    }
}
