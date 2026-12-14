// SPDX-License-Identifier: Apache-2.0
package org.agentos.live;

import java.util.HashMap;
import java.util.Map;

/**
 * Immutable scalar code for generated method bodies. Comparisons yield 1 or 0.
 * A nonzero condition selects the first arm. The other arm is parsed but never
 * executed. All inputs and every executed intermediate must be finite.
 *
 * No user functions, heap access, loops, or dynamically resolved names. Every
 * node is visited at most once per evaluation, without a per-call heap stack.
 */
public final class NumericProgram {
    private static final int MAX_LENGTH = 2048;
    private static final int MAX_TOKENS = 256;
    private static final int MAX_NAMES = 32;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_NESTING = 24;
    private static final int MAX_DEPTH = 32;

    private final Node root;
    private final int arity;

    private NumericProgram(Node root, int arity) {
        this.root = root;
        this.arity = arity;
    }

    public static NumericProgram compile(String expression, String[] symbols) {
        if (expression == null || expression.length() > MAX_LENGTH ||
                symbols == null || symbols.length > MAX_NAMES) {
            throw new IllegalArgumentException("INVALID_PROGRAM_SIZE");
        }
        Parser parser = new Parser(expression, symbols);
        Node root = parser.parse(0, 0);
        if (parser.op != Op.END) throw parser.error("TRAILING_INPUT");
        return new NumericProgram(root, symbols.length);
    }

    /** Values must be in declaration order and stable for the duration of this call. */
    public double evaluate(double[] values) {
        if (values == null || values.length != arity) {
            throw new IllegalArgumentException("ARGUMENT_COUNT");
        }
        for (double value : values) finite(value);
        return root.run(values);
    }

    private static double finite(double x) {
        if (!Double.isFinite(x)) throw new ArithmeticException("NON_FINITE");
        return x;
    }

    private enum Op {
        END, NUMBER, NAME, OPEN, CLOSE, COMMA, QUESTION, COLON,
        NEGATE, ABS, MIN, MAX, EQ(1), NE(1), LT(2), LE(2), GT(2), GE(2),
        ADD(3), SUB(3), MUL(4), DIV(4), REM(4);

        final int priority;
        Op() { this(0); }
        Op(int priority) { this.priority = priority; }
    }

    private static final class Node {
        final Op op;
        final double number;
        final int index;
        final Node a, b, c;
        final int depth;

        Node(Op op, Node a, Node b, Node c) {
            this(op, 0, -1, a, b, c);
        }

        Node(Op op, double number, int index, Node a, Node b, Node c) {
            this.op = op;
            this.number = number;
            this.index = index;
            this.a = a;
            this.b = b;
            this.c = c;
            depth = 1 + Math.max(a == null ? 0 : a.depth,
                    Math.max(b == null ? 0 : b.depth, c == null ? 0 : c.depth));
            if (depth > MAX_DEPTH) throw new IllegalArgumentException("TREE_DEPTH");
        }

        double run(double[] values) {
            switch (op) {
                case NUMBER: return number;
                case NAME: return finite(values[index]);
                case NEGATE: return -a.run(values);
                case ABS: return Math.abs(a.run(values));
                case QUESTION: return a.run(values) != 0 ? b.run(values) : c.run(values);
                default: break;
            }
            double x = a.run(values);
            double y = b.run(values);
            switch (op) {
                case ADD: return finite(x + y);
                case SUB: return finite(x - y);
                case MUL: return finite(x * y);
                case DIV: return finite(x / y);
                case REM: return finite(x % y);
                case MIN: return Math.min(x, y);
                case MAX: return Math.max(x, y);
                case LT: return x < y ? 1 : 0;
                case LE: return x <= y ? 1 : 0;
                case GT: return x > y ? 1 : 0;
                case GE: return x >= y ? 1 : 0;
                case EQ: return x == y ? 1 : 0;
                case NE: return x != y ? 1 : 0;
                default: throw new AssertionError(op);
            }
        }
    }

    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private static boolean initial(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$';
    }
    private static boolean part(char c) { return initial(c) || digit(c); }

    private static final class Parser {
        final String source;
        final Map<String, Integer> symbols = new HashMap<>();
        int start, pos, count;
        Op op;
        String text;

        Parser(String source, String[] names) {
            this.source = source;
            for (int i = 0; i < names.length; i++) {
                String s = names[i];
                if (s == null || s.isEmpty() || s.length() > MAX_NAME_LENGTH ||
                        !initial(s.charAt(0)) || symbols.put(s, i) != null) {
                    throw new IllegalArgumentException("INVALID_SYMBOL");
                }
                for (int j = 1; j < s.length(); j++) {
                    if (!part(s.charAt(j))) throw new IllegalArgumentException("INVALID_SYMBOL");
                }
            }
            next();
        }

        IllegalArgumentException error(String code) {
            return new IllegalArgumentException(code + " at offset " + start);
        }

        char peek() { return pos < source.length() ? source.charAt(pos) : 0; }
        boolean take(char c) {
            if (peek() != c) return false;
            pos++;
            return true;
        }

        void next() {
            while (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n') pos++;
            start = pos;
            if (pos == source.length()) { op = Op.END; return; }
            if (++count > MAX_TOKENS) throw error("TOKEN_LIMIT");
            char c = source.charAt(pos++);
            if (initial(c)) {
                while (part(peek())) pos++;
                if (pos - start > MAX_NAME_LENGTH) throw error("IDENTIFIER_LENGTH");
                op = Op.NAME;
                text = source.substring(start, pos);
                return;
            }
            if (digit(c) || c == '.') {
                if (c == '.' && !digit(peek())) throw error("INVALID_NUMBER");
                while (digit(peek())) pos++;
                if (c != '.' && take('.')) while (digit(peek())) pos++;
                if (take('e') || take('E')) {
                    if (!take('+')) take('-');
                    if (!digit(peek())) throw error("INVALID_EXPONENT");
                    while (digit(peek())) pos++;
                }
                if (pos - start > 64) throw error("NUMBER_LENGTH");
                op = Op.NUMBER;
                text = source.substring(start, pos);
                return;
            }
            switch (c) {
                case '(': op = Op.OPEN; return;
                case ')': op = Op.CLOSE; return;
                case ',': op = Op.COMMA; return;
                case '?': op = Op.QUESTION; return;
                case ':': op = Op.COLON; return;
                case '+': if (peek() != '+') { op = Op.ADD; return; } break;
                case '-': if (peek() != '-') { op = Op.SUB; return; } break;
                case '*': op = Op.MUL; return;
                case '/': op = Op.DIV; return;
                case '%': op = Op.REM; return;
                case '<': op = take('=') ? Op.LE : Op.LT; return;
                case '>': op = take('=') ? Op.GE : Op.GT; return;
                case '=': if (take('=')) { op = Op.EQ; return; } break;
                case '!': if (take('=')) { op = Op.NE; return; } break;
                default: break;
            }
            throw error("UNEXPECTED_CHARACTER");
        }

        void expect(Op wanted) {
            if (op != wanted) throw error("EXPECTED_" + wanted);
            next();
        }

        // Binary operators associate to the left. Both conditional arms can nest.
        Node parse(int minimum, int nesting) {
            if (nesting > MAX_NESTING) throw error("NESTING_LIMIT");
            Node left = primary(nesting);
            while (op.priority > minimum) {
                Op binary = op;
                next();
                left = new Node(binary, left, parse(binary.priority, nesting + 1), null);
            }
            if (minimum == 0 && op == Op.QUESTION) {
                next();
                Node yes = parse(0, nesting + 1);
                expect(Op.COLON);
                return new Node(Op.QUESTION, left, yes, parse(0, nesting + 1));
            }
            return left;
        }

        Node primary(int nesting) {
            if (op == Op.NUMBER) {
                double value = Double.parseDouble(text);
                if (!Double.isFinite(value)) throw error("NON_FINITE_LITERAL");
                next();
                return new Node(Op.NUMBER, value, -1, null, null, null);
            }
            if (op == Op.OPEN) {
                next();
                Node node = parse(0, nesting + 1);
                expect(Op.CLOSE);
                return node;
            }
            if (op == Op.SUB || op == Op.ADD) {
                boolean negate = op == Op.SUB;
                next();
                Node operand = parse(4, nesting + 1);
                return negate ? new Node(Op.NEGATE, operand, null, null) : operand;
            }
            if (op != Op.NAME) throw error("EXPECTED_OPERAND");
            String name = text;
            next();
            if (op != Op.OPEN) {
                Integer index = symbols.get(name);
                if (index == null) throw error("UNKNOWN_SYMBOL");
                return new Node(Op.NAME, 0, index, null, null, null);
            }
            Op function;
            if ("abs".equals(name)) function = Op.ABS;
            else if ("min".equals(name)) function = Op.MIN;
            else if ("max".equals(name)) function = Op.MAX;
            else throw error("UNKNOWN_FUNCTION");
            next();
            Node first = parse(0, nesting + 1);
            Node second = null;
            if (function != Op.ABS) {
                expect(Op.COMMA);
                second = parse(0, nesting + 1);
            }
            expect(Op.CLOSE);
            return new Node(function, first, second, null);
        }
    }
}
