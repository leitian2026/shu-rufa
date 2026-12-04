package com.example.myime;

/**
 * 手指落点提示(0.49.0):键盘记下每个字母键「手指落在键的哪一边」,引擎用它给拼错 / 英文纠错的候选排序。
 * leans 和 code 一样长:第 i 个字符是手指偏向的相邻字母(小写 a-z),没有明显偏向(落在键中间)是空格。
 * 不可变;code 是打这一串时输入串的小写形式,引擎只在 code 正好等于它要查的串时才用,对不上就当没有。
 * 纯 JDK,见 tools/NearKeySelfTest.java。
 */
public final class LeanHint {
    public final String code;
    public final String leans;

    public LeanHint(String code, String leans) {
        this.code = code;
        this.leans = leans;
    }

    /** 是不是适用于这一串(长度一致才用)。 */
    public boolean fits(String s) {
        return s != null && s.equals(code) && leans.length() == s.length();
    }

    /** leans 里有没有任何一个字母有偏向。 */
    public boolean any() {
        for (int i = 0; i < leans.length(); i++) {
            if (leans.charAt(i) != ' ') return true;
        }
        return false;
    }
}
