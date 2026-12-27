// javac --release 17 -g Transfers.java; D8 36.0.0 --debug Transfers.class
public class Transfers {
    public static final int[] data = {1, 2, 3};
    public static int visits;
    public int row;
    public int page;

    public int shift(int size, int height) {
        if (row == 0) {
            int next = page == 0 ? size : page;
            page = next - 1;
            row = height - 1;
        } else {
            row--;
        }
        return page;
    }

    private static int test(int item, int wanted) {
        visits++;
        return item - wanted;
    }

    public static int scan(int wanted) {
        int last = 0;
        for (int item : data) {
            int difference = test(item, wanted);
            if (difference == 0) return item;
            if (difference < 0) last = item;
        }
        return last;
    }
}
