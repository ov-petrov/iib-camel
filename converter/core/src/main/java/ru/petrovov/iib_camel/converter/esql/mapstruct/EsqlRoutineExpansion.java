package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlRoutineIndex.Call;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlRoutineIndex.Routine;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;

import java.util.*;

public final class EsqlRoutineExpansion {

    private static final int MAX_DEPTH = 64;
    private static final int MAX_OUTPUT = 1_000_000;
    private static final Set<String> WORDS = Set.of("CASE", "WHEN", "THEN", "ELSE", "END",
        "NULL", "IS", "NOT", "AND", "OR", "FROM", "FOR", "TRUE", "FALSE");
    private static final Set<String> BUILTINS = Set.of("COALESCE", "LENGTH", "TRIM", "SUBSTRING");

    private final String source;
    private final List<Token> tokens;
    private final EsqlRoutineIndex index;
    private final Set<Routine> active = new HashSet<>();
    private int budget = MAX_OUTPUT;
    private int callDepth;

    private EsqlRoutineExpansion(String source) {
        this.source = source;
        tokens = new EsqlFlowTokens(source).scan();
        index = EsqlRoutineIndex.scan(tokens);
    }

    private record Edit(int end, int originalEnd, Token call) {
    }

    public static final class Expanded {
        private final String text;
        private final NavigableMap<Integer, Edit> edits;
        private final NavigableMap<Integer, Integer> lines = new TreeMap<>();

        Expanded(String source) {
            this(source, source, Collections.emptyNavigableMap());
        }

        private Expanded(String source, String text, NavigableMap<Integer, Edit> edits) {
            this.text = text;
            this.edits = edits;
            if (!edits.isEmpty()) {
                lines.put(source.startsWith("\uFEFF") ? 1 : 0, 1);
                for (int i = 0; i < source.length(); i++) {
                    if (source.charAt(i) == '\n' || source.charAt(i) == '\r') {
                        if (source.startsWith("\r\n", i)) {
                            i++;
                        }
                        lines.put(i + 1, lines.size() + 1);
                    }
                }
            }
        }

        public String text() {
            return text;
        }

        Position position(int offset, int line, int column) {
            var entry = edits.floorEntry(offset);
            if (entry == null) {
                return new Position(line, column);
            }
            var edit = entry.getValue();
            if (offset < edit.end()) {
                return new Position(edit.call().line(), edit.call().column());
            }
            int original = edit.originalEnd() + (offset - edit.end());
            var start = lines.floorEntry(original);
            return new Position(start.getValue(), original - start.getKey() + 1);
        }

        List<Token> scan(String source) {
            var tokens = new EsqlFlowTokens(source).scan();
            if (!edits.isEmpty()) {
                tokens.replaceAll(token -> {
                    var p = position(token.start(), token.line(), token.column());
                    return new Token(token.text(), token.start(), token.end(), p.line(), p.column());
                });
            }
            return tokens;
        }
    }

    public static String expand(String source, boolean draft) {
        return expandMapped(source, draft).text();
    }

    public static Expanded expandMapped(String source, boolean draft) {
        try {
            var expansion = new EsqlRoutineExpansion(source);
            var routines = expansion.index.routines();
            if (routines.size() < 2) {
                return new Expanded(source);
            }
            var entries = routines.stream().filter(Routine::isMain).toList();
            return entries.size() == 1 ? expansion.expandMain(entries.getFirst(), draft) : new Expanded(source);
        } catch (EsqlFlowTokens.Failure failure) {
            if (draft) {
                return new Expanded(source);
            }
            throw failure;
        }
    }

    public static String mainOnly(String expanded) {
        var expansion = new EsqlRoutineExpansion(expanded);
        var text = expanded.toCharArray();
        for (var routine : expansion.index.routines()) {
            if (routine.isMain()) {
                continue;
            }
            int start = expansion.tokens.get(routine.start()).start();
            int end = expansion.tokens.get(routine.end() - 1).end();
            for (int i = start; i < end; i++) {
                if (text[i] != '\n' && text[i] != '\r') {
                    text[i] = ' ';
                }
            }
        }
        return new String(text);
    }

    private Expanded expandMain(Routine main, boolean draft) {
        var edits = new TreeMap<Integer, Edit>();
        var result = new StringBuilder();
        int copied = 0;
        var scope = new Scope(main);
        for (int i = main.bodyStart(); i < main.bodyEnd(); i++) {
            if (field(i)) {
                continue;
            }
            boolean procedure = at(i, "CALL");
            int name = procedure ? i + 1 : i;
            var call = index.callAt(name);
            if (call == null) {
                continue;
            }
            try {
                var routine = resolve(call, main.module());
                if (routine == null) {
                    continue;
                }
                var args = arguments(call.arguments());
                int end = args.end();
                if (procedure) {
                    if (!at(end, ";")) {
                        continue;
                    }
                    end++;
                }
                String replacement = invoke(routine, args, scope, procedure);
                int start = tokens.get(i).start();
                result.append(source, copied, start);
                int offset = result.length();
                result.append(replacement);
                int originalLines = tokens.get(end - 1).line() - tokens.get(i).line();
                long extraLines = originalLines + 1 - replacement.lines().count();
                if (extraLines > 0) {
                    result.append("\n".repeat(Math.toIntExact(extraLines)));
                }
                copied = tokens.get(end - 1).end();
                edits.put(offset, new Edit(result.length(), copied, tokens.get(i)));
                i = end - 1;
            } catch (Unsupported ignored) {
                i = name;
            } catch (EsqlFlowTokens.Failure failure) {
                if (!draft) {
                    throw failure;
                }
                i = name;
            }
        }
        return copied == 0 ? new Expanded(source)
                : new Expanded(source, result.append(source, copied, source.length()).toString(), edits);
    }

    private Routine resolve(Call call, int module) {
        var routine = index.resolve(call, module);
        if (routine == null && index.routines().stream().filter(candidate ->
            (candidate.module() == module || candidate.module() == -1)
                && candidate.name().equalsIgnoreCase(call.name())).count() > 1) {
            throw tokens.get(call.arguments()).error("Ambiguous routine " + call.name());
        }
        return routine;
    }

    private record Range(int start, int end) {
    }

    private record Arguments(List<Range> values, int end) {
    }

    private Arguments arguments(int open) {
        var args = new ArrayList<Range>();
        int start = open + 1;
        int depth = 0;
        for (int i = start; i < tokens.size(); i++) {
            if (depth == 0 && (at(i, ",") || at(i, ")"))) {
                if (start != i) {
                    args.add(new Range(start, i));
                } else if (start != open + 1 || at(i, ",")) {
                    throw new Unsupported();
                }
                if (at(i, ")")) {
                    return new Arguments(args, i + 1);
                }
                start = i + 1;
            } else if (at(i, "(")) {
                depth++;
            } else if (at(i, ")")) {
                depth--;
            } else if (at(i, ";")) {
                break;
            }
        }
        throw new Unsupported();
    }

    private String invoke(Routine routine, Arguments args, Scope caller, boolean procedure) {
        if (callDepth >= MAX_DEPTH || active.contains(routine)) {
            throw tokens.get(routine.start()).error("Recursive or deeply nested routine " + routine.name());
        }
        callDepth++;
        try {
            return expandCall(routine, args, caller, procedure);
        } finally {
            callDepth--;
        }
    }

    private String expandCall(Routine routine, Arguments args, Scope caller, boolean procedure) {
        if (routine.isMain() || procedure != routine.kind().equals("PROCEDURE")) {
            throw new Unsupported();
        }
        var parameters = arguments(routine.start() + 3);
        int tail = parameters.end();
        if (!procedure) {
            if (!at(tail, "RETURNS") || !character(tail + 1)) {
                throw new Unsupported();
            }
            tail += 2;
        }
        if (at(tail, "LANGUAGE") && at(tail + 1, "ESQL")) {
            tail += 2;
        }
        if (tail != routine.headerEnd() || args.values().size() != parameters.values().size()) {
            throw new Unsupported();
        }
        var scope = new Scope(routine);
        for (int i = 0; i < parameters.values().size(); i++) {
            bind(scope, parameters.values().get(i), caller, args.values().get(i), procedure);
        }
        active.add(routine);
        try {
            var body = new Body(routine);
            body.block(scope, 0);
            if (body.cursor != body.end || procedure && scope.output.isEmpty()
                || !procedure && scope.returned == null) {
                throw new Unsupported();
            }
            return checked(procedure ? scope.output.toString() : scope.returned);
        } finally {
            active.remove(routine);
        }
    }

    private void bind(Scope scope, Range parameter, Scope caller, Range actual, boolean procedure) {
        int i = parameter.start();
        boolean writable = at(i, "INOUT");
        if (writable || at(i, "IN")) {
            i++;
        }
        String name = tokens.get(i++).text();
        if (at(i, "CONSTANT")) {
            i++;
        }
        boolean reference = at(i, "REFERENCE");
        if (i + 1 != parameter.end() || (!reference && !character(i))
            || (writable && (!procedure || !reference)) || scope.values.containsKey(name)) {
            throw new Unsupported();
        }
        if (reference) {
            if (!path(actual.start(), actual.end())) {
                throw new Unsupported();
            }
            if (writable && !caller.routine.isMain() && !caller.writable.contains(tokens.get(actual.start()).text())) {
                throw new Unsupported();
            }
            scope.references.add(name);
            if (writable) {
                scope.writable.add(name);
            }
        }
        scope.values.put(name, expression(actual.start(), actual.end(), caller, writable));
    }

    private static final class Scope {
        final Routine routine;
        final Map<String, String> values = new HashMap<>();
        final Set<String> references = new HashSet<>();
        final Set<String> writable = new HashSet<>();
        final Set<String> locals = new HashSet<>();
        final StringBuilder output = new StringBuilder();
        String returned;

        Scope(Routine routine) {
            this.routine = routine;
        }

        Scope copy() {
            var copy = new Scope(routine);
            copy.values.putAll(values);
            copy.references.addAll(references);
            copy.writable.addAll(writable);
            copy.locals.addAll(locals);
            return copy;
        }
    }

    private final class Body {
        int cursor;
        final int end;

        Body(Routine routine) {
            cursor = routine.bodyStart();
            if (at(cursor, "BEGIN") && at(routine.bodyEnd() - 1, "END")) {
                cursor++;
                end = routine.bodyEnd() - 1;
            } else {
                end = routine.end();
            }
        }

        void block(Scope scope, int depth) {
            if (depth >= MAX_DEPTH) {
                throw tokens.get(cursor).error("Routine nesting exceeds " + MAX_DEPTH);
            }
            while (cursor < end && !at(cursor, "END") && !at(cursor, "ELSE") && !at(cursor, "ELSEIF")) {
                if (scope.returned != null) {
                    throw new Unsupported();
                }
                if (at(cursor, "IF")) {
                    branch(scope, depth + 1);
                    continue;
                }
                int start = cursor;
                cursor = index.statementEnd(start, scope.routine, end);
                int last = cursor - 1;
                if (at(start, "DECLARE")) {
                    declare(scope, start, last);
                } else if (at(start, "SET")) {
                    assign(scope, start, last);
                } else if (at(start, "RETURN") && scope.routine.kind().equals("FUNCTION")) {
                    scope.returned = expression(start + 1, last, scope, false);
                } else if (at(start, "RETURN") && depth == 0 && cursor == end && last == start + 1) {
                    return;
                } else if (at(start, "CALL") && scope.routine.kind().equals("PROCEDURE")) {
                    var call = index.callAt(start + 1);
                    var routine = call == null ? null : resolve(call, scope.routine.module());
                    if (routine == null) {
                        throw new Unsupported();
                    }
                    var args = arguments(call.arguments());
                    if (args.end() != last) {
                        throw new Unsupported();
                    }
                    scope.output.append(invoke(routine, args, scope, true)).append(' ');
                } else {
                    throw new Unsupported();
                }
            }
        }

        void declare(Scope scope, int start, int last) {
            String name = tokens.get(start + 1).text();
            boolean constant = at(start + 2, "CONSTANT");
            int type = start + (constant ? 3 : 2);
            if (scope.values.containsKey(name) || !character(type) && !(constant && at(type, "INTEGER"))) {
                throw new Unsupported();
            }
            String initial = type + 1 == last ? "NULL" : expression(type + 1, last, scope, false);
            scope.values.put(name, initial);
            if (!constant) {
                scope.locals.add(name);
            }
        }

        void assign(Scope scope, int start, int last) {
            String name = tokens.get(start + 1).text();
            if (scope.locals.contains(name) && at(start + 2, "=")) {
                scope.values.put(name, expression(start + 3, last, scope, false));
                return;
            }
            if (!scope.routine.kind().equals("PROCEDURE") || !scope.writable.contains(name)) {
                throw new Unsupported();
            }
            int equal = start + 2;
            while (equal < last && !at(equal, "=")) {
                equal++;
            }
            int pathEnd = at(equal - 1, "VALUE") && !field(equal - 1) ? equal - 1 : equal;
            if (!path(start + 1, pathEnd)) {
                throw new Unsupported();
            }
            scope.output.append("SET ").append(expression(start + 1, pathEnd, scope, true))
                .append(pathEnd == equal ? " = " : " VALUE = ")
                .append(expression(equal + 1, last, scope, false)).append("; ");
        }

        void branch(Scope scope, int depth) {
            if (depth >= MAX_DEPTH) {
                throw tokens.get(cursor).error("Routine nesting exceeds " + MAX_DEPTH);
            }
            int start = ++cursor;
            int cases = 0;
            while (cursor < end) {
                if (!field(cursor)) {
                    if (at(cursor, "CASE")) {
                        cases++;
                    } else if (at(cursor, "END")) {
                        cases--;
                    } else if (cases == 0 && at(cursor, "THEN")) {
                        break;
                    }
                }
                cursor++;
            }
            if (cursor >= end) {
                throw new Unsupported();
            }
            String condition = expression(start, cursor, scope, false);
            cursor++;
            var yes = scope.copy();
            var no = scope.copy();
            block(yes, depth);
            if (at(cursor, "ELSEIF")) {
                branch(no, depth + 1);
            } else {
                if (at(cursor, "ELSE")) {
                    cursor++;
                    block(no, depth);
                }
                if (!at(cursor, "END") || !at(cursor + 1, "IF") || !at(cursor + 2, ";")) {
                    throw new Unsupported();
                }
                cursor += 3;
            }
            for (String local : scope.locals) {
                scope.values.put(local, choose(condition, yes.values.get(local), no.values.get(local)));
            }
            if (!yes.output.isEmpty() || !no.output.isEmpty()) {
                scope.output.append("IF ").append(condition).append(" THEN ").append(yes.output);
                if (!no.output.isEmpty()) {
                    scope.output.append("ELSE ").append(no.output);
                }
                scope.output.append("END IF; ");
            }
            if (yes.returned != null || no.returned != null) {
                if (yes.returned == null || no.returned == null) {
                    if (!at(cursor, "RETURN")) {
                        throw new Unsupported();
                    }
                    block(yes.returned == null ? yes : no, depth);
                }
                scope.returned = choose(condition, yes.returned, no.returned);
            }
        }
    }

    private String choose(String condition, String yes, String no) {
        return yes.equals(no) ? yes : checked("CASE WHEN " + condition + " THEN " + yes + " ELSE " + no + " END");
    }

    private String expression(int start, int end, Scope scope, boolean target) {
        if (start >= end) {
            throw new Unsupported();
        }
        var result = new StringBuilder();
        for (int i = start; i < end; i++) {
            var token = tokens.get(i);
            String name = token.text();
            if (i != start && token.start() > tokens.get(i - 1).end()) {
                result.append(' ');
            }
            if (field(i) || !identifier(i)) {
                result.append(name);
                continue;
            }
            var call = index.callAt(i);
            if (call != null) {
                var routine = resolve(call, scope.routine.module());
                if (routine != null) {
                    var args = arguments(call.arguments());
                    if (args.end() > end) {
                        throw new Unsupported();
                    }
                    result.append(invoke(routine, args, scope, false));
                    i = args.end() - 1;
                    continue;
                }
                if (at(i, "EXISTS") && !scope.routine.isMain()) {
                    var args = arguments(call.arguments());
                    if (args.values().size() != 1 || args.end() > end) {
                        throw new Unsupported();
                    }
                    result.append(exists(args.values().getFirst(), scope));
                    i = args.end() - 1;
                    continue;
                }
                if (!BUILTINS.contains(name.toUpperCase(Locale.ROOT)) && !WORDS.contains(name.toUpperCase(Locale.ROOT))) {
                    throw new Unsupported();
                }
            }
            if (scope.values.containsKey(name)) {
                if (!target && scope.writable.contains(name) || at(i + 1, ".") && !scope.references.contains(name)) {
                    throw new Unsupported();
                }
                result.append(scope.values.get(name));
            } else if (WORDS.contains(name.toUpperCase(Locale.ROOT)) || call != null
                || at(i, "InputRoot") || scope.routine.isMain() && !at(i, "Database") && !at(i, "THE")) {
                result.append(name);
            } else {
                throw new Unsupported();
            }
        }
        return checked(result.toString());
    }

    private String exists(Range query, Scope scope) {
        int start = query.start();
        if (!at(start, "SELECT") || !at(start + 1, "1") || !at(start + 2, "FROM")
            || !at(start + 3, "Database") || !at(start + 4, ".")) {
            throw new Unsupported();
        }
        int i = start + 4;
        while (at(i, ".") && identifier(i + 1) && i < start + 10) {
            i += 2;
        }
        if (!at(i, "AS") || !identifier(i + 1) || !at(i + 2, "WHERE")
            || !tokens.get(i + 1).text().equals(tokens.get(i + 3).text())
            || !at(i + 4, ".") || !identifier(i + 5) || !at(i + 6, "=")) {
            throw new Unsupported();
        }
        String header = source.substring(tokens.get(start).start(), tokens.get(i + 6).end());
        return "EXISTS(" + header + " " + expression(i + 7, query.end(), scope, false) + ")";
    }

    private boolean path(int start, int end) {
        if (start >= end || !identifier(start)) {
            return false;
        }
        for (int i = start + 1; i < end; i += 2) {
            if (i + 1 >= end || !(at(i, ".") || at(i, ":")) || !identifier(i + 1)) {
                return false;
            }
        }
        return true;
    }

    private boolean identifier(int i) {
        var name = tokens.get(i).text();
        return name.startsWith("\"") || !name.isEmpty() && (Character.isLetter(name.charAt(0)) || name.startsWith("_"));
    }

    private boolean character(int i) {
        return at(i, "CHARACTER") || at(i, "CHAR");
    }

    private boolean field(int i) {
        return at(i - 1, ".") || at(i - 1, ":");
    }

    private boolean at(int i, String token) {
        return i >= 0 && i < tokens.size() && tokens.get(i).text().equalsIgnoreCase(token);
    }

    private String checked(String text) {
        budget -= text.length();
        if (budget < 0) {
            throw tokens.get(0).error("Expanded routine expressions are too large");
        }
        return text;
    }

    private static final class Unsupported extends RuntimeException {
    }
}
