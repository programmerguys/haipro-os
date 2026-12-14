// SPDX-License-Identifier: Apache-2.0
import org.agentos.live.NumericProgram;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class NumericProgramTest {
    private static final String[] NONE = {};
    private static final double[] EMPTY = {};
    private static int tests;

    static void expect(double expected, double actual) {
        if (Double.doubleToLongBits(expected) != Double.doubleToLongBits(actual))
            throw new AssertionError("Expected " + expected + ", got " + actual);
        tests++;
    }

    static void expression(String source, double expected) {
        expect(expected, NumericProgram.compile(source, NONE).evaluate(EMPTY));
    }

    static void reject(Class<? extends RuntimeException> type, Runnable action) {
        try { action.run(); }
        catch (RuntimeException e) {
            if (!type.isInstance(e)) throw new AssertionError("Wrong exception", e);
            tests++;
            return;
        }
        throw new AssertionError("Accepted invalid input");
    }

    static void invalid(String source, String... names) {
        reject(IllegalArgumentException.class, () -> NumericProgram.compile(source, names));
    }

    static String repeat(String value, int n) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < n; i++) builder.append(value);
        return builder.toString();
    }

    static void precedence() {
        expression("1+2*3 - 12/3", 3);
        expression("8/4/2", 1);
        expression("15-9-3", 3);
        expression("-8 % 3 + +1", -1);
        expression("1 - -2 * 4", 9);
        expression("-(1+2)*-4", 12);
        expression(" .5e+2 + 100E-2 + 5. ", 56);
        expression("1e-1", 0.1);
        expression("(3 > 2) + (1 != 0) + (2 <= 2) + (3 >= 4) + (2 < 4) + (1==2)", 4);
        expression("2==1<3", 0);
        expression("0.0 == -0.0", 1);
        expression("min(0,-0)", -0.0);
        expression("max(-0,0)", 0.0);
        expression("min(abs(-1),max(0,-1))", 0);
        expression("min(1?4:5, 0?11:6)", 4);
        expression("1 ? 0 ? 11 : 22 : 33", 22);
        expression("-1?42:1/0", 42);
        expression("0?1%0:0?1e308*100:17", 17);
        expression("0?min(1,1/0):2*3+4==10?8:0", 8);
        expression(" -0 ? 1 / 0 : abs(-0)", 0);
        expression(" \r\t\n1 + 2\n", 3);
        String[] names = {"x", "x2", "_first", "$rate"};
        NumericProgram p = NumericProgram.compile("max(x+x2, _first) * $rate", names);
        names[0] = "changed";
        double[] values = {0.5f, 4, 0, 2};
        expect(9, p.evaluate(values));
        expect(0.5, values[0]);
        values[2] = 7;
        expect(14, p.evaluate(values));
        NumericProgram checked = NumericProgram.compile("x == 0 ? 0 : 12 / x", new String[]{"x"});
        expect(0, checked.evaluate(new double[]{0}));
        expect(3, checked.evaluate(new double[]{4}));
    }

    static void syntaxAndLimits() {
        for (String bad : new String[]{
                "", " ", "()", "1 2", "1+", "(", "(1", "1)", "*2", "1=1", "1!", "1!=!",
                "1.2.3", ".", ".e2", "1E", "1e- ", "1e++2", "123abc", "1f", "23d", "0x10",
                "x?2", "x?2:", "?3:4", "x?:1", "x?1:2:3", "abs()", "min()", "min(x)",
                "max(1,2,3)", "abs(1,2)", "max(2,)", "x(2)", "1/0 ?", "x || true",
                "Infinity", "NaN", "1e309", "1 ? 2 : 1e999", "0 ? missing : 1",
                "System.exit(0)", "Math.max(x,1)", "Class.forName(x)", "abs.call(x)", "sqrt(9)",
                "x=2", "x+=2", "x++", "x--", "--x", "++x", "x[0]", "x.y", "x;return 1",
                "while(1){}", "for(;;)", "new Object()", "1/* comment */", "x\u0000+1",
                "x \u000b + 2", "'1'", "x\\u003d1", "x -> 4"
        }) invalid(bad, "x");
        invalid(null);
        invalid("x", (String[])null);
        invalid("x", (String)null);
        invalid("x", "x", "x");
        invalid("1", "");
        invalid("1", "2x");
        invalid("1", "x.y");
        invalid("1", "x y");
        invalid("1", repeat("x", 65));
        String name = repeat("q", 64);
        expect(7, NumericProgram.compile(name, new String[]{name}).evaluate(new double[]{7}));
        String[] names = new String[33];
        for (int i = 0; i < names.length; i++) names[i] = "x" + i;
        invalid("1", names);
        invalid(repeat(" ", 2048) + "1");
        expression(repeat(" ", 2047) + "1", 1);
        invalid(repeat("(", 25) + "1" + repeat(")", 25));
        expression(repeat("(", 24) + "1" + repeat(")", 24), 1);
        invalid(repeat("abs(", 102) + "1" + repeat(")", 102));
        invalid(repeat("- ", 900) + "1");
        invalid(repeat("0?1:", 60) + "2");
        invalid("1" + repeat("+1", 32));
        expression("1" + repeat("+1", 31), 32);
        invalid(repeat("7", 65));
        String balanced = "1";
        for (int i = 0; i < 7; i++) balanced = "(" + balanced + "+" + balanced + ")";
        invalid(balanced);
        NumericProgram p = NumericProgram.compile("1", new String[]{"unused"});
        reject(IllegalArgumentException.class, () -> p.evaluate(null));
        reject(IllegalArgumentException.class, () -> p.evaluate(EMPTY));
        reject(IllegalArgumentException.class, () -> p.evaluate(new double[]{1,2}));
        for (double value : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            reject(ArithmeticException.class, () -> p.evaluate(new double[]{value}));
        }
        for (String bad : new String[]{
                "1/0", "0/0", "1%0", "abs(0/0)", "min(2,1/0)", "max(1,1e308*2)",
                "(1e308+1e308)>0", "-1e308-1e308", "1e300*1e300-1", "0/0?1:2",
                "1?1e308*2*0:1"
        }) {
            NumericProgram candidate = NumericProgram.compile(bad, NONE);
            reject(ArithmeticException.class, () -> candidate.evaluate(EMPTY));
        }
    }

    static void concurrency() throws Exception {
        NumericProgram shared = NumericProgram.compile(
                "x < y ? min(abs(x - y),100) : max(x, y) + 1", new String[]{"x","y"});
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                final int id = i;
                tasks.add(workers.submit(() -> {
                    double[] args = new double[2];
                    for (int j = 0; j < 10000; j++) {
                        args[0] = id * 3 + j % 117;
                        args[1] = 127 - j % 127;
                        double expected = args[0] < args[1] ? Math.min(args[1] - args[0], 100) : args[0] + 1;
                        if (shared.evaluate(args) != expected) throw new AssertionError("Concurrent mismatch");
                    }
                }));
            }
            for (Future<?> task : tasks) task.get(20, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        tests++;
    }

    public static void main(String[] args) throws Exception {
        precedence();
        syntaxAndLimits();
        concurrency();
        System.out.println("NumericProgram: " + tests + " checks passed, including 80,000 concurrent evaluations");
    }
}
