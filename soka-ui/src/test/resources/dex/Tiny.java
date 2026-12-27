// javac --release 17 -g:none Tiny.java, 然后用 Android build-tools 36.0.0 d8 --release Tiny.class.
// 将 classes.dex 改名为 Tiny.dex. 测试时无需安装 Android SDK.
public class Tiny {
    public static int calc(int a, int b) { return (a + b) * 3; }
    public static int sub(int a) { return 7 - a; }
    public static int bits(int a, int b) { return ((a ^ b) >>> 3) - 12000; }
    public static int div(int a, int b) { return (a / b) % 7; }
    public static int min() { return Integer.MIN_VALUE; }
    public static int test(int a) { return a > 0 ? a : -a; }
    public static int fail(int a) {
        try { return 1 / a; } catch (ArithmeticException x) { return 1; }
    }
    public int id(int a) { return a; }
    public static int inc(int a, int b) { if (a < b) a += b; return a * 3; }
    public static int safe(int a, int b) { if (b != 0) a /= b; return ~a; }
    public static int guard(int a, int b) { if (a == b) return 1; return a / b; }
    public static int loop(int a) { while (a > 1) a--; return a; }
}
