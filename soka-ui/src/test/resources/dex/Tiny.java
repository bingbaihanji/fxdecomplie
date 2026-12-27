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
    public static int triangle(int n) {
        int value = 0;
        while (n > 0) {
            value += n;
            n--;
        }
        return value;
    }
    public static int diamond(int a, int b) {
        int value;
        if (a > b) value = a + 4;
        else value = b - 7;
        return value * 3;
    }
    public static int multi(int a, int b) {
        if (a < 0) return a * b;
        if (b == 0) return a;
        return a / b;
    }
    public static int dense(int a) {
        switch (a) {
            case 1: case 2: return 4;
            case 3: return 9;
            case 4: return 5;
            case 6: return -2;
            case 7: return 35;
            case 8: return 40;
            case 9: return 45;
            case 10: return 50;
            case 11: return 55;
            case 12: return 60;
            case 13: return 65;
            case 14: return 70;
            case 15: return 75;
            case 16: return 80;
            default: return 3;
        }
    }
    public static int sparse(int a) {
        switch (a) {
            case -450: case 800: return 77;
            case 912: return 9;
            case 7200: return -3;
            case 2500: return 15;
            case 3000: return 18;
            case 3500: return 21;
            case 4000: return 24;
            case 4500: return 27;
            case 5000: return 30;
            case 5500: return 33;
            case 6000: return 36;
            case 6500: return 39;
            case 7000: return 42;
            default: return 42;
        }
    }
}
