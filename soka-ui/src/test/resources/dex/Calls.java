// javac --release 17 -g:none Calls.java; D8 36.0.0 --release Calls.class
public class Calls {
    public volatile int state;
    public String text;
    public float[] samples;

    public int tick(int delta) { return state += delta; }
    public void mark(int value) { state = value; }
    private int twice(int i) { return i * 2; }
    public static int sum(int a, int b, int c, int d, int e, int f) { return a+b+c+d+e+f; }
    public int range(int a, int b, int c, int d, int e, int f) { return sum(a,b,c,d,e,f); }
    public int chain() { return twice(Integer.parseInt(text.trim())); }
    public int effects(int value) {
        mark(value);
        tick(1);
        return Math.max(tick(2), tick(-4));
    }
    public int beforeThrow(int value) {
        state = value;
        int i = Integer.parseInt(text);
        state = i;
        return state;
    }
    public int count() { return samples == null ? 0 : samples.length / 2; }
    public int orDefault() {
        int n = Integer.parseInt(text);
        return n == 0 ? twice(state) : n;
    }
    public int update(int count, int rows) {
        if (state == 0) {
            state = (count == 0 ? rows : count) - 1;
        } else {
            state--;
        }
        return state;
    }
}
