package com.example.myime;

/**
 * 笔画页单字的排序键(越大越靠前)。从高到低:
 *   字形档(3 = 偏好的那种字形里的常用字,2 = 另一种字形里的常用字,1 = 没字频的生僻字) >
 *   笔画数刚好等于输入的 > 字频(2 倍一档) > 精确字频 > 笔画短的。
 * 「我选过的」排在这一切前面,由调用方另外处理(键 = 1<<62 | 学习排序)。
 *
 * sf = 简体字频(8105 字表),tf = 繁体字频(朙月拼音),没有的是 0 或 1;>1 才算"常用"。
 * 字在两边都常用(人、的这类通用字)时,两种偏好下都是 3 档,只是同档里看偏好那一边的字频。
 * tf 全是 0(旧词库没有繁体字频)时,两种偏好的排序和以前完全一样。
 */
public final class StrokeRank {
    private StrokeRank() {}

    public static long key(int sf, int tf, boolean tradFirst, boolean exact, int len) {
        boolean sfOk = sf > 1;
        boolean tfOk = tf > 1;
        long tier;
        int f;
        if (tradFirst) {
            tier = tfOk ? 3L : (sfOk ? 2L : 1L);
            f = tfOk ? tf : sf;
        } else {
            tier = sfOk ? 3L : (tfOk ? 2L : 1L);
            f = sfOk ? sf : (tfOk ? tf : sf);
        }
        long octave = 32 - Integer.numberOfLeadingZeros(Math.max(f, 0));   // 0..32
        return (tier << 60)
                | (exact ? 1L << 59 : 0L)
                | (octave << 53)
                | ((long) f << 18)
                | (long) (255 - Math.min(len, 255));
    }

    /**
     * 笔画页一个字的最终排序键(越大越靠前)。从高到低分 5 档:
     *   5  用户在这串笔画下亲手选过的(UserFreq.isExplicit):先看最近几次里出现几次,再看最近一次的时间
     *   4  笔画正好写完的字、选过的(在别处选过或前缀带过来的):按最近选的
     *   3  笔画正好写完的字、没选过的、有字频的常用字:按字频
     *   2  还没写完的字、选过的(前缀带过来的):按最近选的
     *   1  其余:按 key() 的次序(字形档 > 笔画数刚好 > 字频 > 笔画短)
     * 所以「打完了整个字」比「从更长笔画带过来的字」靠前(十在 hs 下不会被在 hsh 下选过的土、工压到后面),
     * 而用户亲手在这串笔画下选的字永远最前。生僻的(没字频的)正好写完的字不进 3 档,和以前一样靠后。
     * learned = UserFreq.rank() 的结果,0 = 没选过。档位放在第 48 位以上;下面的低 48 位:
     * 选过的用 learned 本身(最高位在第 47 位),没选过的用重新打包的 key(字段次序不变,只是挤成 48 位)。
     */
    public static long finalKey(long learned, int sf, int tf, boolean tradFirst, boolean exact, int len) {
        if (learned != 0L) {
            long g = UserFreq.isExplicit(learned) ? 5L : (exact ? 4L : 2L);
            return (g << 48) | learned;
        }
        boolean common = sf > 1 || tf > 1;
        return ((exact && common ? 3L : 1L) << 48) | packed(sf, tf, tradFirst, exact, len);
    }

    /** key() 的同一套字段,挤成 48 位(字形档 2 位、正好 1 位、字频档 6 位、字频 31 位、笔画短 8 位),大小次序和 key() 完全一致。 */
    static long packed(int sf, int tf, boolean tradFirst, boolean exact, int len) {
        boolean sfOk = sf > 1;
        boolean tfOk = tf > 1;
        long tier;
        int f;
        if (tradFirst) {
            tier = tfOk ? 3L : (sfOk ? 2L : 1L);
            f = tfOk ? tf : sf;
        } else {
            tier = sfOk ? 3L : (tfOk ? 2L : 1L);
            f = sfOk ? sf : (tfOk ? tf : sf);
        }
        long octave = 32 - Integer.numberOfLeadingZeros(Math.max(f, 0));
        return (tier << 46)
                | (exact ? 1L << 45 : 0L)
                | (octave << 39)
                | ((long) Math.max(f, 0) << 8)
                | (long) (255 - Math.min(len, 255));
    }
}
