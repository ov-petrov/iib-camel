package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Op;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Operation;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;

import java.util.EnumSet;
import java.util.function.Function;

final class EsqlStringJava {

    private final EnumSet<Op> used = EnumSet.noneOf(Op.class);

    String render(Operation operation, Function<Value, String> render) {
        var args = operation.arguments();
        String first = render.apply(args.getFirst());
        var op = operation.op();
        if (op == Op.EQUAL) {
            String second = render.apply(args.get(1));
            if (args.get(1) instanceof Text) {
                return second + ".equals(" + first + ")";
            }
            if (args.getFirst() instanceof Text) {
                return first + ".equals(" + second + ")";
            }
            used.add(op);
            return "sqlEquals(" + first + ", " + second + ")";
        }
        used.add(op);
        return switch (op) {
            case EXISTS -> first;
            case TRIM -> "trim(" + first + ")";
            case LENGTH -> "length(" + first + ")";
            case SUBSTRING -> "substring(" + first + ", " + number(args.get(1)) + ", " + number(args.get(2)) + ")";
            case CONCAT -> "concat(" + first + ", " + render.apply(args.get(1)) + ")";
            case CHOICE -> "(" + first + " ? " + render.apply(args.get(1)) + " : " + render.apply(args.get(2)) + ")";
            case AND -> "(" + first + " && " + render.apply(args.get(1)) + ")";
            case OR -> "(" + first + " || " + render.apply(args.get(1)) + ")";
            case IS_NULL -> "(" + first + " == null)";
            case IS_NOT_NULL -> "(" + first + " != null)";
            case EQUAL -> throw new IllegalStateException();
        };
    }

    private static int number(Value argument) {
        return Integer.parseInt(((Text) argument).value());
    }

    static String helpers() {
        return helpers(EnumSet.of(Op.TRIM, Op.LENGTH, Op.SUBSTRING));
    }

    String usedHelpers() {
        return helpers(used);
    }

    private static String helpers(EnumSet<Op> used) {
        var out = new StringBuilder();
        if (used.contains(Op.EQUAL)) {
            out.append("""

                    private static boolean sqlEquals(java.lang.String left, java.lang.String right) {
                        return left != null && left.equals(right);
                    }
                """);
        }
        if (used.contains(Op.TRIM)) {
            out.append("""

                    private static java.lang.String trim(java.lang.String text) {
                        if (text == null) {
                            return null;
                        }
                        int start = 0;
                        int end = text.length();
                        while (start < end && text.charAt(start) == ' ') {
                            start++;
                        }
                        while (end > start && text.charAt(end - 1) == ' ') {
                            end--;
                        }
                        return text.substring(start, end);
                    }
                """);
        }
        if (used.contains(Op.SUBSTRING)) {
            out.append("""

                    private static java.lang.String substring(java.lang.String text, int start, int length) {
                        if (text == null) {
                            return null;
                        }
                        int size = text.codePointCount(0, text.length());
                        int from = (int) java.lang.Math.clamp((long) start - 1, 0, size);
                        int to = (int) java.lang.Math.clamp((long) start - 1 + length, from, size);
                        return text.substring(text.offsetByCodePoints(0, from), text.offsetByCodePoints(0, to));
                    }
                """);
        }
        if (used.contains(Op.LENGTH)) {
            out.append("""

                    private static java.lang.String length(java.lang.String text) {
                        return text == null ? null : java.lang.Integer.toString(text.codePointCount(0, text.length()));
                    }
                """);
        }
        if (used.contains(Op.CONCAT)) {
            out.append("""

                    private static java.lang.String concat(java.lang.String left, java.lang.String right) {
                        return left == null || right == null ? null : left + right;
                    }
                """);
        }
        return out.toString();
    }
}
