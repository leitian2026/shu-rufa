# 联想小表(assoc.bin)

联想里「刚上屏一个词后,下一个词 / 下一个字是什么」的数据,放在 `app/src/main/assets/assoc.bin`(约 5 MB,随 App 自带,不用安装),
手机上由 `AssocPack.java` 读取:一次二分查找 + 解出十几个很短的字符串,没有任何现场试探。

## 为什么不用搭配模型(gram.bin / 万象语法模型)做联想

用 `tools/gram/eval_gold.tsv` 的 1200 句、3422 个词边界量过(前 6 个里有没有后一个词 / 它的首字):

| 办法 | 下一个词 | 下一个字 |
|---|---|---|
| 基线:不看上文,直接给全局最常用的 6 个 | 6.4% | 13.2% |
| 原来:用搭配模型现场试探(补满后) | 约 0.5% | 约 11% |
| 直接查原始万象 .gram(上文 = 末 1~2 个字) | 1.3% | 6.6% |
| **Sunpinyin 二元(现在用的 assoc.bin)** | **11.0%** | **20.6%** |
| Sunpinyin 三元(没用) | 前两个词的组合 99% 查不到 | |

万象模型是用来给「已经输入了拼音、有一批候选词」排序的,不是预测下一个词;它的分数大量并列,候选里很多是整句短语。
哈希校验位只有 16 位,联想要把 1500 个字各试探一遍,每次大约有 1~2 个不存在的组合被误认成存在(「我们→禁」「今天→箭」),所以也不再用。

## 数据来源和许可

数据来自 Sunpinyin 的语言模型(`lm_sc.t3g` + `pydict_sc.bin`,Debian/Ubuntu 的 `sunpinyin-data` 包,来源 open-gram 项目)。
这份数据的许可是 **CC BY-SA 3.0**(见 `sunpinyin-data` 包里的版权文件):**使用要署名,由它派生出的数据(包括 `assoc.bin`)要按同样的协议(CC BY-SA 3.0)发布**。
代码不受影响。App 的「词库管理」页和本说明保留了出处。

## 怎么重新生成(只在电脑上)

```
sudo apt install sunpinyin-data sunpinyin-utils
python3 tools/assoc/make_assoc.py /usr/lib/x86_64-linux-gnu/sunpinyin/data assoc.tsv
javac -encoding UTF-8 -d /tmp/ap app/src/main/java/com/example/myime/AssocPack.java tools/BuildAssocPack.java
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/ap BuildAssocPack assoc.tsv app/src/main/assets/assoc.bin
```

`make_assoc.py` 做的事:从 `pydict_sc.bin` 取出「词编号 → 汉字」词表,让 `tslminfo` 按 ARPA 格式打印语言模型,只看一元和二元;
每个上文词取概率最高的 12 个下一个词(全是汉字、不超过 6 个字),再把前 60 个词按首字合并概率,取最高的 8 个字;
空字符串那一条放全局最常用的词和字,别的上文词不够数、或者查不到时拿它补满。上文词查不到时先用它末 2 个字、再用末 1 个字查。

## 怎么评测

```
javac -encoding UTF-8 -d /tmp/eap app/src/main/java/com/example/myime/AssocPack.java tools/assoc/EvalAssocPack.java
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp /tmp/eap EvalAssocPack lex.tsv app/src/main/assets/assoc.bin tools/gram/eval_gold.tsv
```

(`lex.tsv` 用 `tools/gram/make_lex.py` 生成,只用来切词。)

## 注意

- 语料是几年前的新闻类文章,书面语偏多,口语和网络用语偏弱,词表只有 7 万多个词;评测句子是自己编的,没有你的学习数据,真实命中率可能不同。
- 「吃 → 饭」这类会被当成一个词「吃饭」的,模型里没有「吃 → 饭」这一条;那种由词库补全那一路(`followers`)负责。
- 三元(100 万组)没有用:实测 99% 的位置查不到前两个词的组合。
