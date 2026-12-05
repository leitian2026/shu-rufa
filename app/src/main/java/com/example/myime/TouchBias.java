package com.example.myime;

/**
 * 个人触点偏移(0.49.0):每个人按键习惯偏一点(往下、往一边),这里学出这个平均偏移,把落点往回挪一点再判断按的是哪个键。
 * 偏移用「键宽 / 键高的几分之几」存,所以换键盘大小、横竖屏都通用;屏幕横向分 3 个区各学一份(左手拇指、右手拇指偏的方向不一样)。
 * 只用「没有争议」的按键来学(挪不挪都落在同一个键上),边界上的按键不拉动平均值;偏移限制在 ±15% 以内,
 * 每个区攒够 MIN_SAMPLES 次才开始挪,所以不会越学越偏。
 * 计算量:每次按键一次滑动平均(几次乘加),没有分配;只在有变化时存盘(见 KeyboardView)。
 * 纯 JDK,见 tools/TouchBiasSelfTest.java。
 */
public final class TouchBias {
    public static final int ZONES = 3;
    public static final float CLAMP = 0.15f;      // 偏移最大是键宽 / 键高的 15%
    public static final int MIN_SAMPLES = 24;     // 一个区至少这么多次按键才开始挪
    public static final float NUDGE = 0.01f;      // 每次「按错了」的反馈挪多少(键宽 / 键高的 1%)
    private static final float ALPHA = 0.03f;     // 滑动平均的速度
    private static final float MAX_SAMPLE = 0.5f; // 偏移超过半个键的不算(不是这个键)

    /** 手指偏向哪边:不明显 / 左 / 右 / 上 / 下。 */
    public static final int LEAN_NONE = 0, LEAN_LEFT = 1, LEAN_RIGHT = 2, LEAN_UP = 3, LEAN_DOWN = 4;

    private final float[] dx = new float[ZONES];
    private final float[] dy = new float[ZONES];
    private final int[] cnt = new int[ZONES];
    private boolean dirty;

    /** 横向第几个区(0 .. ZONES-1)。 */
    public static int zoneOf(float x, float width) {
        if (width <= 0f) return 1;
        int z = (int) (x / width * ZONES);
        return z < 0 ? 0 : (z >= ZONES ? ZONES - 1 : z);
    }

    /** 这个区现在是否已经在挪(攒够了样本且偏移不是零)。 */
    public boolean active(int zone) {
        return cnt[zone] >= MIN_SAMPLES;
    }

    /** 要加到落点横坐标上的像素数(键宽 keyW)。没攒够样本是 0。 */
    public float shiftX(int zone, float keyW) {
        return active(zone) ? -dx[zone] * keyW : 0f;
    }

    /** 要加到落点纵坐标上的像素数(键高 keyH)。没攒够样本是 0。 */
    public float shiftY(int zone, float keyH) {
        return active(zone) ? -dy[zone] * keyH : 0f;
    }

    /**
     * 记一次按键:fx / fy 是落点相对所按键中心的偏移,单位是键宽 / 键高(右、下为正)。
     * 偏移超过半个键的忽略。
     */
    public void learn(int zone, float fx, float fy) {
        if (fx > MAX_SAMPLE || fx < -MAX_SAMPLE || fy > MAX_SAMPLE || fy < -MAX_SAMPLE) return;
        int n = cnt[zone];
        float a = n < 1 / ALPHA ? 1f / (n + 1) : ALPHA;   // 开头几十次用普通平均,之后用滑动平均
        dx[zone] = clamp(dx[zone] + (fx - dx[zone]) * a);
        dy[zone] = clamp(dy[zone] + (fy - dy[zone]) * a);
        if (n < Integer.MAX_VALUE) cnt[zone] = n + 1;
        dirty = true;
    }

    private static float clamp(float v) {
        return v > CLAMP ? CLAMP : (v < -CLAMP ? -CLAMP : v);
    }

    /**
     * 按错的反馈(0.50.0):用户把某个字母改成了它的相邻键(点了「是不是 xxx」,或打错后马上退格改成相邻的字母),
     * 说明手指落在了本来要按的键的反方向。lean 是「从按错的键指向本来要按的键」的方向(LEAN_LEFT 等):
     * 本来要按的键在左边,说明手指落在了它的右边,所以这个区的偏移往右加一点(落点会往左挪),其余方向同理。
     * 每次只动 NUDGE(键宽 / 键高的 1%),受 CLAMP 限制;不算进样本数(不会让一个没攒够样本的区提前开始挪)。
     */
    public void nudge(int zone, int lean) {
        switch (lean) {
            case LEAN_LEFT: dx[zone] = clamp(dx[zone] + NUDGE); break;
            case LEAN_RIGHT: dx[zone] = clamp(dx[zone] - NUDGE); break;
            case LEAN_UP: dy[zone] = clamp(dy[zone] + NUDGE); break;
            case LEAN_DOWN: dy[zone] = clamp(dy[zone] - NUDGE); break;
            default: return;
        }
        dirty = true;
    }

    public boolean dirty() {
        return dirty;
    }

    public void clearDirty() {
        dirty = false;
    }

    public void reset() {
        for (int i = 0; i < ZONES; i++) {
            dx[i] = 0f;
            dy[i] = 0f;
            cnt[i] = 0;
        }
        dirty = true;
    }

    /** 存成一行文字:每个区 dx,dy,次数,用 ; 隔开。 */
    public String encode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ZONES; i++) {
            if (i > 0) sb.append(';');
            sb.append(dx[i]).append(',').append(dy[i]).append(',').append(Math.min(cnt[i], 100000));
        }
        return sb.toString();
    }

    /** 读回 encode 的结果;格式不对就保持全零(不抛异常)。 */
    public void decode(String s) {
        reset();
        dirty = false;
        if (s == null) return;
        try {
            String[] zs = s.split(";");
            if (zs.length != ZONES) return;
            float[] tx = new float[ZONES];
            float[] ty = new float[ZONES];
            int[] tn = new int[ZONES];
            for (int i = 0; i < ZONES; i++) {
                String[] f = zs[i].split(",");
                if (f.length != 3) return;
                tx[i] = clamp(Float.parseFloat(f[0]));
                ty[i] = clamp(Float.parseFloat(f[1]));
                tn[i] = Math.max(0, Integer.parseInt(f[2]));
                if (Float.isNaN(tx[i]) || Float.isNaN(ty[i])) return;
            }
            System.arraycopy(tx, 0, dx, 0, ZONES);
            System.arraycopy(ty, 0, dy, 0, ZONES);
            System.arraycopy(tn, 0, cnt, 0, ZONES);
        } catch (RuntimeException e) {
            reset();
            dirty = false;
        }
    }

    /**
     * 手指偏向哪个相邻键:fx / fy 同上(键宽 / 键高的几分之几)。
     * 偏移在键的边缘附近(绝对值 >= thr)才算有偏向;横竖都偏时取偏得多的那一边。
     */
    public static int leanOf(float fx, float fy, float thr) {
        float ax = fx < 0 ? -fx : fx;
        float ay = fy < 0 ? -fy : fy;
        if (ax < thr && ay < thr) return LEAN_NONE;
        if (ax >= ay) return fx < 0 ? LEAN_LEFT : LEAN_RIGHT;
        return fy < 0 ? LEAN_UP : LEAN_DOWN;
    }
}
