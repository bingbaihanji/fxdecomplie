public class Cleanup {
    public static int nested(int x) {
        try {
            try {
                return Actions.run(x);
            } finally {
                Actions.clean(x);
            }
        } finally {
            Actions.finish(x);
        }
    }

    public static int multi(int x) {
        try {
            if (x == 0) return Actions.run(x);
            return Actions.run(1);
        } finally {
            Actions.clean(x);
        }
    }

    public int locks(int x) {
        synchronized (this) {
            synchronized (this) {
                return Actions.run(x);
            }
        }
    }
}

class Actions {
    static String trace = "";
    static int failures;

    static int run(int x) {
        trace += "run(" + x + ")";
        if ((failures & 1) != 0) throw new IllegalArgumentException("run");
        return x + 10;
    }

    static void clean(int x) {
        trace += "clean(" + x + ")";
        if ((failures & 2) != 0) throw new IllegalStateException("clean");
    }

    static void finish(int x) {
        trace += "finish(" + x + ")";
        if ((failures & 4) != 0) throw new UnsupportedOperationException("finish");
    }
}
