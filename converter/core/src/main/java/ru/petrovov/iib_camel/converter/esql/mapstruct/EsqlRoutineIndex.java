package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

final class EsqlRoutineIndex {

    record Routine(String kind, String name, int start, int headerEnd, int bodyStart, int bodyEnd,
                   int end, int module) {
        boolean isMain() {
            return module >= 0 && kind.equals("FUNCTION") && name.equalsIgnoreCase("Main");
        }
    }

    record Call(String qualifier, String name, int arguments) {
    }

    private static final Set<String> END_QUALIFIERS = Set.of("IF", "FOR", "WHILE", "LOOP", "REPEAT",
            "CASE", "MODULE");
    private static final Set<String> STATEMENT_BOUNDARIES = Set.of(";", "BEGIN", "THEN", "ELSE", "DO",
            "ATOMIC", "LOOP", "REPEAT");
    private static final Set<String> SIMPLE_BODY = Set.of("RETURN", "CALL", "SET", "DECLARE", "THROW",
            "PROPAGATE", "DELETE", "CREATE", "MOVE", "INSERT", "UPDATE", "RESIGNAL", "EVAL", "PASSTHRU", "LOG");
    private static final Set<String> COMPOUND = Set.of("IF", "FOR", "WHILE", "LOOP", "REPEAT", "CASE");

    private final List<Token> tokens;
    private final Map<Integer, Routine> routines = new LinkedHashMap<>();
    private String schema = "";

    private EsqlRoutineIndex(List<Token> tokens) {
        this.tokens = tokens;
    }

    static EsqlRoutineIndex scan(List<Token> tokens) {
        var index = new EsqlRoutineIndex(tokens);
        index.scan();
        return index;
    }

    Routine at(int start) {
        return routines.get(start);
    }

    List<Routine> routines() {
        return List.copyOf(routines.values());
    }

    Routine resolve(Call call, int module) {
        if (call.qualifier().isEmpty() && module >= 0) {
            var local = find(call.name(), module);
            if (!local.isEmpty()) {
                return local.size() == 1 ? local.getFirst() : null;
            }
        }
        if (call.qualifier().isEmpty() || call.qualifier().equals(schema)) {
            var inSchema = find(call.name(), -1);
            return inSchema.size() == 1 ? inSchema.getFirst() : null;
        }
        return null;
    }

    boolean mayWriteArgument(Routine routine, int ordinal) {
        if (routine == null) {
            return true;
        }
        int parameter = routine.start() + 4;
        int depth = 0;
        for (int i = parameter; i < routine.headerEnd(); i++) {
            if (depth == 0 && (at(i, ",") || at(i, ")"))) {
                if (i > parameter && ordinal-- == 0) {
                    return at(parameter, "OUT") || at(parameter, "INOUT");
                }
                if (at(i, ")")) {
                    break;
                }
                parameter = i + 1;
            } else if (at(i, "(")) {
                depth++;
            } else if (at(i, ")")) {
                depth--;
            }
        }
        return true;
    }

    private List<Routine> find(String name, int module) {
        return routines.values().stream()
                .filter(routine -> routine.module() == module && routine.name().equalsIgnoreCase(name))
                .toList();
    }

    Call callAt(int start) {
        if (!isName(start)) {
            return null;
        }
        int name = start;
        while (at(name + 1, ".") && isName(name + 2)) {
            name += 2;
        }
        if (!at(name + 1, "(")) {
            return null;
        }
        var qualifier = new StringBuilder();
        for (int i = start; i < name; i += 2) {
            if (!qualifier.isEmpty()) {
                qualifier.append('.');
            }
            qualifier.append(identifier(i));
        }
        return new Call(qualifier.toString(), identifier(name), name + 1);
    }

    private void scan() {
        int module = -1;
        for (int i = 0; !at(i, "");) {
            if (at(i, "BROKER") && at(i + 1, "SCHEMA") && isName(i + 2)) {
                i += 2;
                var name = new StringBuilder(identifier(i++));
                while (at(i, ".") && isName(i + 1)) {
                    name.append('.').append(identifier(i + 1));
                    i += 2;
                }
                schema = name.toString();
            } else if (at(i, "CREATE") && at(i + 2, "MODULE")) {
                module = i;
                i += 3;
            } else if (at(i, "END") && at(i + 1, "MODULE")) {
                module = -1;
                i += 2;
            } else if (routineStart(i)) {
                var routine = routine(i, module);
                routines.put(i, routine);
                i = routine.end();
            } else {
                i++;
            }
        }
    }

    private Routine routine(int start, int module) {
        int name = start + 2;
        if (!isName(name) || !at(name + 1, "(")) {
            throw token(name).error("expected routine name and parameter list");
        }
        int body = afterParameters(name + 1);
        while (!at(body, "BEGIN") && !at(body, ";") && !at(body, "EXTERNAL")
                && !COMPOUND.contains(keyword(body)) && !isSimpleBody(body)
                && !(isName(body) && at(body + 1, ":") && at(body + 2, "BEGIN"))) {
            checkBoundary(body, start);
            body++;
        }

        boolean external = at(body, "EXTERNAL");
        int end = statement(body, start);
        int bodyStart = external || at(body, ";") ? end - 1 : body;
        return new Routine(keyword(start + 1), identifier(name), start, body, bodyStart, end - 1, end, module);
    }

    private int afterParameters(int start) {
        int depth = 1;
        for (int i = start + 1; ; i++) {
            if (at(i, ";") || at(i, "")) {
                throw token(i).error("unterminated routine parameter list");
            }
            if (at(i, "(")) {
                depth++;
            } else if (at(i, ")") && --depth == 0) {
                return i + 1;
            }
        }
    }

    int statementEnd(int start, Routine routine, int limit) {
        return statement(start, routine.start(), limit);
    }

    private int statement(int start, int routine) {
        return statement(start, routine, tokens.size() - 1);
    }

    private int statement(int start, int routine, int limit) {
        var blocks = new ArrayDeque<String>();
        for (int i = start; ; i++) {
            if (i >= limit && !at(i, "")) {
                throw token(i).error("unverified statement boundary");
            }
            checkBoundary(i, routine);
            if (at(i, ";") && blocks.isEmpty()) {
                return i + 1;
            }
            if (at(i, "BEGIN") && !field(i)) {
                blocks.push("BEGIN");
            } else if (at(i, "CASE") && !field(i)) {
                blocks.push("CASE");
            } else if (COMPOUND.contains(keyword(i)) && !field(i) && startsStatement(start, i)) {
                blocks.push(keyword(i));
            } else if (at(i, "END") && !field(i) && !blocks.isEmpty()) {
                String qualifier = keyword(i + 1);
                if (END_QUALIFIERS.contains(qualifier)) {
                    if (blocks.peek().equals(qualifier)) {
                        blocks.pop();
                    }
                    i++;
                } else if (blocks.peek().equals("CASE")) {
                    blocks.pop();
                } else if (blocks.peek().equals("BEGIN") && (at(i + 1, ";")
                        || isName(i + 1) && at(i + 2, ";"))) {
                    blocks.pop();
                }
            }
        }
    }

    private boolean isSimpleBody(int i) {
        return SIMPLE_BODY.contains(keyword(i));
    }

    private void checkBoundary(int i, int routine) {
        if (at(i, "") || routineStart(i) || at(i, "END") && at(i + 1, "MODULE")
                || at(i, "CREATE") && at(i + 2, "MODULE")) {
            throw token(i).error("unterminated routine " + identifier(routine + 2));
        }
    }

    private boolean routineStart(int start) {
        return at(start, "CREATE") && (at(start + 1, "PROCEDURE") || at(start + 1, "FUNCTION"));
    }

    private boolean startsStatement(int start, int i) {
        if (i - 2 >= start && at(i - 1, ":")) {
            i -= 2;
        }
        return i == start || STATEMENT_BOUNDARIES.contains(keyword(i - 1));
    }

    private boolean field(int i) {
        return i > 0 && at(i - 1, ".");
    }

    private boolean isName(int i) {
        String text = token(i).text();
        return text.matches("[A-Za-z_][A-Za-z_0-9]*") || text.startsWith("\"");
    }

    private String identifier(int i) {
        String text = token(i).text();
        return text.startsWith("\"") ? text.substring(1, text.length() - 1).replace("\"\"", "\"") : text;
    }

    private String keyword(int i) {
        return token(i).text().toUpperCase(Locale.ROOT);
    }

    private boolean at(int i, String text) {
        return token(i).text().equalsIgnoreCase(text);
    }

    private Token token(int i) {
        return tokens.get(Math.min(i, tokens.size() - 1));
    }
}
