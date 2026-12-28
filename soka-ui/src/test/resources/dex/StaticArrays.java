/** D8 36.0.0, min-api 21. 混合宽度和奇数长度验证载荷对齐与符号扩展. */
public class StaticArrays {
    public static final int[] rates = {96000, 48000, 44100, 22050, 16000, 11025, 8000};
    public static final byte[] bytes = {-128, -1, 0, 1, 127};
    public static final short[] shorts = {-32768, -1, 0, 1, 32767};
    public static final char[] chars = {0, 1, 127, 32768, 65535};
    public static final boolean[] flags = {false, true, false, true, true};
    public static final long[] longs = {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE};
    public static final float[] floats = {-0.0f, 0.5f, -1f, 3.25f, Float.MIN_VALUE};
    public static final double[] doubles = {-0.0, 0.5, -1, 3.25, Double.MIN_VALUE};
}
