# 搭配模型包(gram.bin)怎么生成

手机上用的 `gram.bin` 是从万象语法模型里抽出来的、剪过枝的搭配表(格式见 `app/src/main/java/com/example/myime/GramPack.java`)。
整个过程只在电脑上做一次,需要:g++、JDK 17+、python3,以及约 1 GB 内存和磁盘。

1. **下载原始数据**
   - 万象语法模型简体版 `wanxiang-lts-zh-hans.gram`(约 380 MB):<https://github.com/amzxyz/rime-wanxiang-data/releases> 的 LTS 发布里。数据许可 CC BY 4.0,使用要署名。
   - 雾凇拼音 <https://github.com/iDvel/rime-ice>,只用它的 `cn_dicts/` 做词表(GPL-3.0,不进成品)。
2. **做词表**:`python3 tools/gram/make_lex.py rime-ice/cn_dicts lex.tsv`
3. **抽取**(留两类键:① 能切成「前 K 个多字词 + 少量常用单字、至少两段」的搭配;② 上文 3 个字(都是词频最高的 C 个单字)+ 名次 ≤ K 的 2~4 字词,5~7 个字——原始万象模型的键就是「上文几个字 + 候选词」,② 是解码器按整词查时要用的,见 `GramPack.hasContext`):
   ```
   g++ -O2 -o extract_gram tools/gram/extract_gram.cpp
   ./extract_gram wanxiang-lts-zh-hans.gram lex.tsv 60000 k60000.tsv 3500     # 约 1.5 分钟;第 5 个参数 C 默认 3500
   ```
   K 越大越准越大。**取 K = 6 万、C = 3500 时约 4011 万条、124.5 MB**(1200 句整句首选正确率 75.0%,见下面「评测结果」)。旧版(只留①、键最长 4 个字)K = 5000 是 28 MB。
4. **打包**(键最长 7 个字,更长的丢掉;需要 `-Xmx3g`):
   ```
   javac -encoding UTF-8 -d /tmp/gp app/src/main/java/com/example/myime/GramPack.java tools/BuildGramPack.java
   java -Xmx3g -Dfile.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp /tmp/gp BuildGramPack k60000.tsv gram.bin
   ```
5. **评测**(可选):`EvalGram.java` 用真实的 `SentenceDecoder` + `lex.tsv` 在 `eval_gold.tsv`(1200 句「句子<Tab>拼音」,分成 `eval_dev.tsv` 800 句和 `eval_val.tsv` 400 句)上比较有无搭配模型的首选正确率:
   ```
   D=app/src/main/java/com/example/myime
   javac -encoding UTF-8 -d /tmp/ev $D/{GramPack,Syllabary,SafeFile,LearnShare,UserFreq,UserChain,UserWords,UserChars,Fuzzy,SentenceDecoder}.java \
         tools/stub/com/example/myime/ErrorHint.java tools/gram/EvalGram.java
   java -Xmx3g -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/ev EvalGram lex.tsv tools/gram/eval_gold.tsv gram.bin
   ```


   **怎么用 dev / val**:`eval_gold.tsv` 是全部 1200 句,`eval_dev.tsv`(800)和 `eval_val.tsv`(400)是它按类别均匀切开的两半(同音易混、口语、购物出行、工作、技术、学习、健康、新闻、人名地名、数字时间、长句、多音字各一份)。选参数(比如抽取词数 K、要不要丢超过 4 个字的键)只看 `eval_dev.tsv`;选定以后再在 `eval_val.tsv` 上跑**一次**确认,不要拿 val 反复调。两个文件没有重叠。
6. **联想评测**(可选):`EvalAssoc.java` 用和手机上同一份逻辑(`Assoc.nextChars` / `Assoc.nextWords`),拿 `eval_gold.tsv` 的句子按词库切词,在每个相邻两个词的边界上统计「后一个词有没有出现在联想里」(下一个字的第 1 / 前 3 / 前 6 个命中率,下一个词的前 4 个命中率)。不含「词库补全」和「我自己的接词记录」。常数(1500 个常用字、下限 80、前 4 个字展开、每个字看前 48 个词)要和 `Engine.kt` 里的保持一致:
   ```
   D=app/src/main/java/com/example/myime
   javac -encoding UTF-8 -d /tmp/ea $D/GramPack.java $D/Assoc.java tools/gram/EvalAssoc.java
   java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/ea EvalAssoc lex.tsv gram.bin tools/gram/eval_gold.tsv v
   ```
   最后的 `v` 会把没命中的词边界逐条列出来。改联想之前先跑一次记下数字,改完再跑一次对比。

## 注意

- 搭配分不是概率:原始值随字串长度上升,不能直接当条件概率用,所以 `SentenceDecoder` 里用「字节值 / 10 − 8」再乘一个权重。
- 只按值高低剪枝会变差(低值的搭配同样有用),也不要随机丢条目;按词频名次限定词表是目前验证过有效的剪法。
- 评测句子是自己写的、共 1200 句(每句不超过 48 个字母,多音字读音逐个核对过),调参容易过拟合,权重 0.4 附近很平,不要在这上面精调。

## 评测结果(1200 句首选整句完全正确;词库和 App 一致)

| | 比较集 800 | 验证集 400 | 合计 |
|---|---|---|---|
| 不用搭配模型 | 499 | 252 | 62.6% |
| 旧版搭配表(K = 6 万,键最长 4 个字,只查词的开头 1~2 个字) | 577 | 293 | 72.5% |
| **新版(K = 6 万、C = 3500,键最长 7 个字,按整词查上文 3 个字)** | **601** | **299** | **75.0%** |

- 候选排序前 20 名里有正确答案的占 91%~95%,但第一名只有 75% 左右,所以提升空间在「排序」,不在「生成」。用原始万象模型的全部键给这 20 个候选重新打分,上限约 78%;补全「上文 3 个字 + 1 个字」那一大类键(约 4700 万条、110 MB)能再多 10 句左右,不值得。
- 加分值 `GRAM_CTX_BONUS` = 4.0 在比较集上选(2~6 之间差别很小),验证集上确认。哈希校验位 16 位和 24 位对结果没有影响(24 位:比较集 603、验证集 299)。
- 每句耗时和旧版没有区别(电脑上约 1.5 ms)。

