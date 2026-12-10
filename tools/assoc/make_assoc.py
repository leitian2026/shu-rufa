#!/usr/bin/env python3
# 从 Sunpinyin 的语言模型(lm_sc.t3g + pydict_sc.bin)算出联想用的「上一个词 → 下一个词 / 下一个字」小表(TSV),
# 再用 tools/BuildAssocPack.java 打包成 assoc.bin。用法见 tools/assoc/README.md。
#
#   python3 tools/assoc/make_assoc.py [数据目录] 输出.tsv
#
# 数据目录默认 /usr/lib/x86_64-linux-gnu/sunpinyin/data(Debian/Ubuntu: apt install sunpinyin-data sunpinyin-utils),
# 里面要有 lm_sc.t3g 和 pydict_sc.bin;还要有命令 tslminfo(sunpinyin-utils 带的)。
#
# 做法:
#   1. pydict_sc.bin 里有「词编号 → 汉字」的词表(头 12 字节:词数、结点数、字符串区偏移;字符串区是 4 字节字符、以 0 结尾),
#      写成 tslminfo 能读的文字词表。
#   2. tslminfo -v -p -l 词表 lm_sc.t3g 把语言模型按 ARPA 格式打印出来(每行带汉字),只看一元和二元。
#   3. 每个上文词取概率最高的 12 个下一个词(全是汉字、不超过 6 个字),再把前 60 个词按首字合并概率,取最高的 8 个字。
#   4. 空字符串那一条放全局最常用的词和字,别的上文词不够数时用它补满。
# 数据许可证:CC BY-SA 3.0(见 tools/assoc/README.md),assoc.bin 是它的派生数据,要保持署名和相同方式共享。
import collections
import os
import re
import struct
import subprocess
import sys
import tempfile

MAX_KEY = 8        # 上文词最长几个字(手机上联想的上文最多 6 个字)
MAX_NEXT = 6       # 下一个词最长几个字
N_WORDS = 12
N_CHARS = 8
CHAR_POOL = 60     # 按首字合并概率时看前多少个下一个词


def hz(w):
    return bool(w) and all('\u4e00' <= c <= '\u9fff' for c in w)


def read_words(path):
    d = open(path, 'rb').read()
    wc, _nc, so = struct.unpack('<3I', d[:12])
    n = (len(d) - so) // 4
    arr = struct.unpack('<%dI' % n, d[so:so + 4 * n])
    words, cur = [], []
    for c in arr:
        if c == 0:
            words.append(''.join(chr(x) for x in cur))
            cur = []
            if len(words) == wc:
                break
        else:
            cur.append(c)
    return words


def main():
    args = sys.argv[1:]
    if len(args) == 1:
        data_dir, out = '/usr/lib/x86_64-linux-gnu/sunpinyin/data', args[0]
    elif len(args) == 2:
        data_dir, out = args
    else:
        print(__doc__)
        return 2
    words = read_words(os.path.join(data_dir, 'pydict_sc.bin'))
    print('词表', len(words), '个词')
    with tempfile.TemporaryDirectory() as tmp:
        dp = os.path.join(tmp, 'dict.txt')
        with open(dp, 'w', encoding='utf-8') as f:
            for i, w in enumerate(words):
                if w:
                    f.write('%s %d\n' % (w, i))
        proc = subprocess.Popen(['tslminfo', '-v', '-p', '-l', dp, os.path.join(data_dir, 'lm_sc.t3g')],
                                stdout=subprocess.PIPE, text=True, encoding='utf-8')
        uni = {}
        bi = collections.defaultdict(list)
        lvl = 0
        numre = re.compile(r'((?:\s+\d+\.\d+){1,2})\s+\(\d+,\d+\)\s*$')
        for line in proc.stdout:
            line = line.rstrip('\n')
            if line.startswith('\\') and 'gram' in line:
                lvl = int(line[1])
                if lvl >= 3:
                    break            # 三元不用(实测 99% 的位置查不到前两个词的组合)
                continue
            if lvl < 1:
                continue
            m = numre.search(line)
            if not m:
                continue
            nums = [float(x) for x in m.group(1).split()]
            ws = line[:m.start()].split(' ')
            if len(ws) < lvl:
                continue
            if lvl == 1:
                if ws[0]:
                    uni[ws[0]] = nums[0]
            elif lvl == 2 and ws[1]:
                bi[ws[0]].append((nums[0], ws[1]))
        proc.kill()
    print('一元', len(uni), '个,二元上文', len(bi), '个')
    rows = []
    for key, lst in bi.items():
        if not hz(key) or len(key) > MAX_KEY:
            continue
        lst = sorted(((p, w) for p, w in lst if hz(w) and len(w) <= MAX_NEXT), reverse=True)
        if not lst:
            continue
        ws = [w for _p, w in lst[:N_WORDS]]
        agg = collections.Counter()
        for p, w in lst[:CHAR_POOL]:
            agg[w[0]] += p
        cs = ''.join(c for c, _ in agg.most_common(N_CHARS))
        rows.append((key, ws, cs))
    gw = [w for w, _p in sorted(((w, p) for w, p in uni.items() if hz(w) and len(w) <= MAX_NEXT), key=lambda x: -x[1])[:N_WORDS]]
    ca = collections.Counter()
    for w, p in uni.items():
        if hz(w):
            ca[w[0]] += p
    gc = ''.join(c for c, _ in ca.most_common(N_CHARS))
    rows.append(('', gw, gc))
    rows.sort(key=lambda r: r[0])
    with open(out, 'w', encoding='utf-8') as f:
        for key, ws, cs in rows:
            f.write('%s\t%s\t%s\n' % (key, ' '.join(ws), cs))
    print('写出', out, len(rows), '条;全局词', gw, '全局字', gc)
    return 0


if __name__ == '__main__':
    sys.exit(main())
