package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

import java.util.*;

public final class EsqlFlowProjection {

    public record Result(String payload, List<Event> events) {
        public Result {
            events = List.copyOf(events);
        }
    }

    public record Event(String kind, int line, int column, String statement, List<String> conditions,
                        String detail) {
        public Event {
            conditions = List.copyOf(conditions);
        }

        public Event(String kind, int line, int column, String statement, List<String> conditions) {
            this(kind, line, column, statement, conditions, "");
        }
    }

    private static final Set<String> HEADERS = Set.of("Properties", "MQMD", "MQRFH2", "MQRFH",
            "MQCIH", "MQDLH", "MQIIH", "MQMDE", "MQRMH", "MQSAPH", "MQWIH", "MQXQH",
            "HTTPRequestHeader", "HTTPResponseHeader", "HTTPInputHeader", "JMSProperties",
            "JMSTransport", "JMSHeader", "JMSCorrelationID", "MQIMS");
    private static final int MAX_NESTING = 128;

    private final String source;
    private final boolean iterative;
    private final char[] projected;
    private final List<Token> tokens;
    private final List<Event> events = new ArrayList<>();
    private final Set<String> headerReferences = new HashSet<>();
    private final Set<String> environmentReferences = new HashSet<>();
    private final Set<String> characterLocals = new HashSet<>();
    private EsqlRoutineIndex routines;
    private int module;
    private int index;
    private int writes;
    private int environmentEffects;
    private int localEffects;
    private int iterativeDeclarations;
    private boolean sentPayload;
    private boolean mayHaveClearedPayload;
    private boolean passthrough;
    private boolean unsafe;

    private EsqlFlowProjection(String source, boolean iterative) {
        this(new EsqlRoutineExpansion.Expanded(source), iterative);
    }

    private EsqlFlowProjection(EsqlRoutineExpansion.Expanded expanded, boolean iterative) {
        this.source = expanded.text();
        this.iterative = iterative;
        this.projected = source.toCharArray();
        this.tokens = expanded.scan(source);
    }

    public static Result project(String source) {
        return new EsqlFlowProjection(Objects.requireNonNull(source, "source"), false).project();
    }

    public static Result review(String source) {
        return review(source, false);
    }

    public static Result review(String source, boolean iterative) {
        return review(new EsqlRoutineExpansion.Expanded(Objects.requireNonNull(source, "source")), iterative);
    }

    public static Result review(EsqlRoutineExpansion.Expanded expanded, boolean iterative) {
        String source = expanded.text();
        EsqlFlowProjection analysis;
        try {
            analysis = new EsqlFlowProjection(expanded, iterative);
        } catch (EsqlFlowTokens.Failure e) {
            var prefix = new EsqlFlowProjection(source.substring(0, e.location().start()), iterative);
            return prefix.inventory(e, "Ошибка чтения ESQL. Проверена только часть до указанной позиции.");
        }
        try {
            var result = analysis.project();
            var database = EsqlDatabaseInventory.scan(source, analysis.tokens);
            var events = new ArrayList<>(result.events());
            events.addAll(database);
            boolean databaseWrite = database.stream().anyMatch(event -> "DB_WRITE".equals(event.kind()));
            return new Result(databaseWrite ? null : result.payload(), events);
        } catch (EsqlFlowTokens.Failure e) {
            return analysis.inventory(e, "Полный структурный разбор невозможен. Выполнен обзор всего файла.");
        }
    }

    private Result inventory(EsqlFlowTokens.Failure failure, String reason) {
        var candidates = new ArrayList<Event>();
        var location = failure.location();
        candidates.add(new Event("UNSAFE", location.line(), location.column(), failure.getMessage(), List.of(),
                reason + " Кандидаты не подтверждают условия и достижимость. "
                        + "Маппер не создан, чтобы не потерять часть преобразования."));
        candidates.addAll(EsqlStructureInventory.scan(source, tokens, this::headerOperation));
        if (routines == null) {
            candidates.addAll(EsqlExitInventory.scan(source, tokens, 0, tokens.size() - 1, false));
        } else {
            for (var routine : routines.routines()) {
                routineEvent(candidates, routine);
                candidates.addAll(EsqlExitInventory.scan(source, tokens, routine.bodyStart(), routine.bodyEnd(),
                        !routine.isMain()));
            }
        }
        candidates.addAll(EsqlDatabaseInventory.scan(source, tokens));
        return new Result(null, candidates);
    }

    private Result project() {
        routines = EsqlRoutineIndex.scan(tokens);
        if (at("BROKER", "SCHEMA")) {
            int start = index;
            index += 2;
            name();
            while (at(".")) {
                index++;
                name();
            }
            if (at(";")) {
                index++;
            }
            remove("MANUAL", start, List.of());
        }
        schemaMembers();
        module = index;
        expect("CREATE", "COMPUTE", "MODULE");
        name();
        boolean main = false;
        while (!at("END", "MODULE")) {
            if (at("DECLARE")) {
                declarations();
            } else if (at("CREATE", "FUNCTION", "Main")) {
                if (main) {
                    throw token(index).error("duplicate Main");
                }
                main = true;
                var entry = routines.at(index);
                routineEvent(events, entry);
                expect("CREATE", "FUNCTION", "Main", "(", ")", "RETURNS", "BOOLEAN", "BEGIN");
                var continuation = block(List.of(), 0);
                if (continuation != null) {
                    var end = token(index);
                    events.add(new Event("FALLTHROUGH", end.line(), end.column(), "END", continuation,
                            "Из Main можно дойти до конца без явного RETURN. Проверьте этот путь в IIB/ACE."));
                    unsafe = true;
                }
                expect("END", ";");
                if (index != entry.end()) {
                    throw token(index).error("Main boundary does not match routine index");
                }
                checkFunctionUses(entry);
            } else if (at("CREATE", "FUNCTION") || at("CREATE", "PROCEDURE")) {
                routine();
            } else {
                throw token(index).error("expected Main, procedure, declaration or END MODULE");
            }
        }
        if (!main) {
            throw token(index).error("missing Main");
        }
        if (writes == 0) {
            reject(index, "No XML payload assignments to map", List.of());
        }
        expect("END", "MODULE", ";");
        schemaMembers();
        if (!at("")) {
            throw token(index).error("expected end of module source");
        }
        return new Result(unsafe ? null : new String(projected), events);
    }

    private void declarations() {
        while (at("DECLARE")) {
            int start = index;
            statementEnd();
            declaration(start, List.of());
        }
    }

    private void schemaMembers() {
        while (true) {
            if (at("DECLARE")) {
                declarations();
            } else if (at("PATH")) {
                int start = index;
                statementEnd();
                remove("MANUAL", start, List.of());
            } else if (routines.at(index) != null && routines.at(index).module() == -1) {
                routine();
            } else {
                return;
            }
        }
    }

    private void routine() {
        var routine = routines.at(index);
        routineEvent(events, routine);
        events.addAll(EsqlExitInventory.scan(source, tokens, routine.bodyStart(), routine.bodyEnd(), true));
        linkRoutineCalls(routine);
        erase(index, routine.end());
        index = routine.end();
    }

    private void routineEvent(List<Event> target, EsqlRoutineIndex.Routine routine) {
        var start = token(routine.start());
        var end = token(routine.end() - 1);
        target.add(new Event(routine.isMain() ? "ENTRY_ROUTINE" : "ROUTINE", start.line(), start.column(), text(routine.start(), routine.headerEnd()),
                List.of(), "%s %s · %s · границы %d:%d–%d:%d.".formatted(routine.kind(), routine.name(),
                routine.module() < 0 ? "область схемы" : "область модуля", start.line(), start.column(),
                end.line(), end.column())));
    }

    private void linkRoutineCalls(EsqlRoutineIndex.Routine caller) {
        for (int i = caller.bodyStart(); i < caller.bodyEnd(); i++) {
            if (matches(i, "CALL") && !matches(i - 1, ".") && !matches(i - 1, ":")) {
                var call = routines.callAt(i + 1);
                var callee = call == null ? null : routines.resolve(call, caller.module());
                event("ROUTINE_CALL", i, call == null ? token(i).text() : text(i, call.arguments()),
                        List.of(), "Внутри %s. %s".formatted(caller.name(), callDetail(callee)));
            }
        }
    }

    private String callDetail(EsqlRoutineIndex.Routine routine) {
        if (routine == null) {
            return "Объявление в доступной области этого файла не определено. Проверьте другой файл или PATH.";
        }
        var defined = token(routine.start());
        return "%s %s объявлена в %d:%d. Реализация вызова не переносится автоматически."
                .formatted(routine.kind(), routine.name(), defined.line(), defined.column());
    }

    private void checkFunctionUses(EsqlRoutineIndex.Routine main) {
        for (int i = main.bodyStart(); i < main.bodyEnd(); i++) {
            if (matches(i - 1, ".") || matches(i - 1, ":") || matches(i - 1, "CALL")) {
                continue;
            }
            var call = routines.callAt(i);
            var callee = call == null ? null : routines.resolve(call, module);
            if (callee == null) {
                continue;
            }
            String name = text(i, call.arguments());
            if (projected[token(i).start()] == ' ') {
                event("ROUTINE_CALL", i, name, List.of(), callDetail(callee)
                        + " Выражение относится к части ESQL, не перенесённой в маппер.");
            } else {
                reject(i, name + ": " + callDetail(callee)
                        + " Результат вызова нужен XML-маппингу; требуется перенести логику функции.", List.of());
            }
        }
    }

    private List<String> block(List<String> guards, int depth) {
        var incomingReferences = new HashSet<>(environmentReferences);
        var incomingLocals = new HashSet<>(characterLocals);
        try {
            return blockStatements(guards, depth);
        } finally {
            environmentReferences.clear();
            environmentReferences.addAll(incomingReferences);
            characterLocals.clear();
            characterLocals.addAll(incomingLocals);
        }
    }

    private List<String> blockStatements(List<String> guards, int depth) {
        if (depth > MAX_NESTING) {
            throw token(index).error("maximum IF nesting depth exceeded");
        }
        while (!at("END") && !at("ELSE") && !at("ELSEIF")) {
            if (guards == null) {
                throw token(index).error("unreachable statement after an exit");
            }
            if (at("IF")) {
                guards = branch(guards, depth);
            } else if (at("WHILE")) {
                loop(guards, depth);
            } else if (iterative && (at("FOR") || at("REPEAT"))) {
                int start = index;
                iterativeLoop(depth);
                retainPayload(start, guards);
                events.addAll(EsqlExitInventory.scan(source, tokens, start + 1, index, false));
            } else {
                int start = index;
                if (containsOpaqueControl(start)) {
                    throw token(index).error("manual analysis required for " + token(index).text());
                }
                statementEnd();
                if (matches(start, "RETURN")) {
                    var outcome = EsqlExitSemantics.returned(tokens.subList(start, index));
                    if (outcome.maySend()) {
                        noteClearedPayload(start, guards);
                    }
                    event("RETURN", start, text(start, index), guards, outcome.detail());
                    unsafe |= !outcome.valid();
                    if (depth > 0) {
                        sentPayload |= writes > 0 && outcome.maySend();
                    }
                    if (depth > 0 || !(matches(start, "RETURN", "TRUE", ";")
                            || matches(start, "RETURN", "FALSE", ";"))) {
                        erase(start, index);
                    }
                    guards = null;
                } else if (matches(start, "THROW")) {
                    event("EXCEPTION", start, text(start, index), guards,
                            "Исключение. Итоговый путь зависит от обработчиков, Failure и связей .msgflow.");
                    erase(start, index);
                    guards = null;
                } else {
                    statement(start, guards, depth);
                }
            }
        }
        return guards;
    }

    private void iterativeLoop(int depth) {
        if (at("FOR")) {
            index++;
            condition("DO");
            iterativeBody(depth + 1, Set.of("END"));
            expect("END", "FOR", ";");
        } else {
            expect("REPEAT");
            iterativeBody(depth + 1, Set.of("UNTIL"));
            expect("UNTIL");
            condition("END");
            expect("REPEAT", ";");
        }
    }

    private void iterativeBody(int depth, Set<String> stops) {
        if (depth > MAX_NESTING) {
            throw token(index).error("maximum payload control nesting depth exceeded");
        }
        while (!stops.contains(keyword(index))) {
            if (at("FOR") || at("REPEAT")) {
                iterativeLoop(depth);
            } else if (at("IF")) {
                iterativeBranch(depth);
            } else if (at("END") || at("ELSE") || at("ELSEIF") || at("UNTIL")) {
                throw token(index).error("unexpected " + token(index).text() + " in payload loop; expected "
                        + String.join(", ", stops.stream().sorted().toList()));
            } else if (at("WHILE") || containsOpaqueControl(index) && !at("LEAVE") && !at("ITERATE")
                    && !at("RESIGNAL") && !at("EVAL")) {
                throw token(index).error("manual analysis required for " + token(index).text() + " in payload loop");
            } else if (at("CALL")) {
                int start = index;
                statementEnd();
                var call = routines.callAt(start + 1);
                var callee = call == null ? null : routines.resolve(call, module);
                event("CALL", start, text(start, index), List.of("внутри цикла"), callDetail(callee));
                if (callee != null) {
                    reject(start, "Влияние вызова на тело цикла не проанализировано.", List.of("внутри цикла"));
                }
            } else {
                statementEnd();
            }
        }
    }

    private void iterativeBranch(int depth) {
        do {
            index++;
            condition("THEN");
            iterativeBody(depth + 1, Set.of("END", "ELSEIF", "ELSE"));
        } while (at("ELSEIF"));
        if (at("ELSE")) {
            index++;
            iterativeBody(depth + 1, Set.of("END"));
        }
        expect("END", "IF", ";");
    }

    private String keyword(int start) {
        return token(start).text().toUpperCase(java.util.Locale.ROOT);
    }

    private boolean containsOpaqueControl(int start) {
        return (matches(start, "DECLARE") && (matches(start + 1, "EXIT", "HANDLER")
                || matches(start + 1, "CONTINUE", "HANDLER")))
                || Set.of("BEGIN", "CASE", "LOOP", "REPEAT", "FOR", "LEAVE", "ITERATE", "RESIGNAL", "EVAL")
                        .contains(keyword(start))
                || matches(start + 1, ":");
    }

    private void loop(List<String> guards, int depth) {
        int start = index++;
        int previousWrites = writes;
        int previousEffects = environmentEffects;
        int previousLocals = localEffects;
        int previousDeclarations = iterativeDeclarations;
        String predicate = condition("DO");
        event("MANUAL", start, text(start, index), guards);
        var bodyGuards = plus(guards, "WHILE (" + predicate + ")");
        var successor = block(bodyGuards, depth + 1);
        expect("END", "WHILE", ";");
        if (writes != previousWrites || environmentEffects != previousEffects || localEffects != previousLocals
                || iterativeDeclarations != previousDeclarations || !bodyGuards.equals(successor)) {
            reject(start, "Loop contains payload writes, workspace changes or an abrupt exit", guards);
        }
        erase(start, index);
    }

    private String condition(String delimiter) {
        int start = index;
        while (!at(delimiter)) {
            if (at(";")) {
                throw token(index).error("expected " + delimiter);
            }
            step();
        }
        if (index == start) {
            throw token(index).error("empty condition");
        }
        return text(start, index++);
    }

    private List<String> branch(List<String> guards, int depth) {
        int start = index;
        int firstBranchEvent = events.size();
        int previousWrites = writes;
        int previousEffects = environmentEffects;
        int previousLocals = localEffects;
        int previousDeclarations = iterativeDeclarations;
        var remaining = guards;
        var successors = new ArrayList<List<String>>();
        boolean returns = false;
        do {
            index++;
            var predicate = condition("THEN");
            var successor = block(plus(remaining, predicate), depth + 1);
            if (successor == null) {
                returns = true;
            } else {
                successors.add(successor);
                returns |= successor.size() > remaining.size() + 1;
            }
            remaining = plus(remaining, "NOT TRUE (" + predicate + ")");
        } while (at("ELSEIF"));

        int alternate = -1;
        if (at("ELSE")) {
            index++;
            if (successors.isEmpty() && writes == 0 && previousEffects == environmentEffects
                    && previousLocals == localEffects && previousDeclarations == iterativeDeclarations) {
                alternate = index;
            }
            var successor = block(remaining, depth + 1);
            returns |= successor == null || successor.size() > remaining.size();
            remaining = successor;
        }
        if (remaining != null) {
            successors.add(remaining);
        }
        int end = index;
        expect("END", "IF", ";");
        if (previousWrites == writes && previousEffects == environmentEffects
                && previousLocals == localEffects && previousDeclarations == iterativeDeclarations) {
            erase(start, index);
        } else if (alternate >= 0 && remaining != null) {
            erase(start, alternate);
            erase(end, index);
        } else if (returns) {
            var exits = events.subList(firstBranchEvent, events.size()).stream()
                    .filter(event -> "RETURN".equals(event.kind()) || "EXCEPTION".equals(event.kind()))
                    .map(event -> event.kind() + " " + event.line() + ":" + event.column())
                    .distinct().toList();
            event("UNSAFE", start, "Abrupt exit in a payload branch requires separate routing", guards,
                    exits.isEmpty() ? "" : "Выходы в этой ветке: " + String.join(", ", exits) + ".");
            unsafe = true;
        }
        if (!returns) {
            return guards;
        }
        if (successors.isEmpty()) {
            return null;
        }
        if (successors.size() == 1) {
            return successors.getFirst();
        }
        var paths = successors.stream()
                .map(path -> "(" + String.join(") AND (", path.subList(guards.size(), path.size())) + ")")
                .toList();
        return plus(guards, "(" + String.join(") OR (", paths) + ")");
    }

    private void statement(int start, List<String> guards, int depth) {
        if (matches(start, "DECLARE")) {
            if (matches(start + 2, "CHARACTER") || matches(start + 2, "CHAR")) {
                characterLocals.add(referenceName(start + 1));
                retainLocal(start, guards);
            } else if (!iterative && matches(start + 2, "ROW", ";")) {
                retainLocal(start, guards);
            } else if (iterative && matches(start + 2, "INTEGER")) {
                iterativeDeclarations++;
                event("PAYLOAD", start, text(start, index), guards);
            } else {
                declaration(start, guards);
            }
        } else if (matches(start, "CALL")) {
            var call = routines.callAt(start + 1);
            var callee = call == null ? null : routines.resolve(call, module);
            if (!iterative && call != null && EsqlRowProcedures.supports(tokens, callee)
                && !callHasInto(call)) {
                if (argumentCount(call) != EsqlRowProcedures.inputs(tokens, callee) + 1) {
                    reject(start, "Incorrect procedure argument count", guards);
                }
                event("CALL", start, text(start, index), guards,
                    "Результат ROW возвращает метод репозитория. Тело процедуры нужно реализовать отдельно.");
                retainLocal(start, guards);
                return;
            }
            event("CALL", start, text(start, index), guards, callDetail(callee));
            if (call != null && callHasInto(call)) {
                reject(start, "CALL ... INTO записывает результат; перенесите присваивание вручную.", guards);
            } else if (call != null) {
                String dependency = manualCallDependency(call, callee);
                if (dependency != null) {
                    reject(start, dependency, guards);
                }
            }
            erase(start, index);
        } else if (matches(start, "PROPAGATE")) {
            var outcome = EsqlExitSemantics.propagation(tokens.subList(start, index));
            boolean retain = contains(start, "DELETE", "NONE");
            if (outcome.maySend()) {
                noteClearedPayload(start, guards);
            }
            sentPayload |= writes > 0 && (outcome.maySend() || !retain);
            if (!retain) {
                mayHaveClearedPayload |= writes > 0;
                if (depth == 0 && outcome.maySend()) {
                    passthrough = false;
                }
            }
            unsafe |= !outcome.valid();
            event("EXIT", start, text(start, index), guards, outcome.detail());
            erase(start, index);
        } else if (matches(start, "SET", "OutputRoot", ".", "XMLNSC", "=", "InputRoot", ".", "XMLNSC", ";")
                || matches(start, "SET", "OutputRoot", "=", "InputRoot", ";")) {
            if (writes > 0) {
                reject(start, "Full message copy would replace previous XML writes", guards);
            }
            passthrough = true;
            remove("PASSTHROUGH", start, guards);
        } else if (matches(start, "SET") && matches(start + 2, "=")
                && characterLocals.contains(referenceName(start + 1))) {
            retainLocal(start, guards);
        } else if ((matches(start, "SET") && environmentPath(start + 1))
                || (matches(start, "CREATE", "FIELD") && environmentPath(start + 2))) {
            retainEnvironment(start, guards);
        } else if (headerOperation(start)) {
            remove("HEADER", start, guards);
        } else if (matches(start, "SET", "OutputLocalEnvironment", ".")) {
            remove("MANUAL", start, guards);
        } else if (matches(start, "SET") || iterative && matches(start, "CREATE", "LASTCHILD")) {
            retainPayload(start, guards);
        } else {
            reject(start, text(start, index), guards);
        }
    }

    private int argumentCount(EsqlRoutineIndex.Call call) {
        int depth = 1;
        int count = 1;
        for (int i = call.arguments() + 1; i < index; i++) {
            if (matches(i, "(")) {
                depth++;
            } else if (matches(i, ")") && --depth == 0) {
                return count;
            } else if (depth == 1 && matches(i, ",")) {
                count++;
            }
        }
        return -1;
    }

    private String manualCallDependency(EsqlRoutineIndex.Call call, EsqlRoutineIndex.Routine callee) {
        int depth = 1;
        int argument = call.arguments() + 1;
        int ordinal = 0;
        for (int i = argument; i < index; i++) {
            if (depth == 1 && (matches(i, ",") || matches(i, ")"))) {
                if (i - argument == 1) {
                    if (environmentPath(argument)) {
                        return "В CALL передана ссылка на рабочее дерево Environment. "
                                + "Перенесите вызов явно, чтобы не потерять изменения дерева.";
                    }
                    if (characterLocals.contains(referenceName(argument)) && routines.mayWriteArgument(callee, ordinal)) {
                        return "CALL может изменить локальную переменную через OUT или INOUT. "
                                + "Перенесите вызов явно, чтобы не потерять присваивание.";
                    }
                }
                if (i > argument && callee != null && routines.mayWriteArgument(callee, ordinal)) {
                    return "CALL с выходным параметром нельзя пропустить при переносе XML-маппинга.";
                }
                if (matches(i, ")")) {
                    break;
                }
                ordinal++;
                argument = i + 1;
            } else if (matches(i, "(")) {
                depth++;
            } else if (matches(i, ")")) {
                depth--;
            }
        }
        return null;
    }

    private boolean callHasInto(EsqlRoutineIndex.Call call) {
        int depth = 0;
        for (int i = call.arguments(); i < index; i++) {
            if (matches(i, "(")) {
                depth++;
            } else if (matches(i, ")")) {
                depth--;
            } else if (depth == 0 && matches(i, "INTO")) {
                return true;
            }
        }
        return false;
    }

    private void retainPayload(int start, List<String> guards) {
        if (sentPayload || passthrough) {
            reject(start, "Cannot merge distinct propagated bodies or overwrite a full tree copy", guards);
        }
        writes++;
        event("PAYLOAD", start, text(start, index), guards);
    }

    private void noteClearedPayload(int start, List<String> guards) {
        if (mayHaveClearedPayload) {
            event("MANUAL", start, "После PROPAGATE выходное дерево могло быть очищено. "
                    + "Проверьте содержимое сообщения на этом выходе вручную.", guards);
        }
    }

    private void declaration(int start, List<String> guards) {
        if (matches(start + 2, "NAMESPACE")) {
            return;
        }
        if (matches(start + 2, "REFERENCE", "TO")) {
            if (environmentPath(start + 4)) {
                environmentReferences.add(referenceName(start + 1));
                retainEnvironment(start, guards);
                return;
            }
            environmentReferences.remove(referenceName(start + 1));
            if (headerPath(start + 4)) {
                if (guards.isEmpty()) {
                    headerReferences.add(token(start + 1).text());
                }
                remove("HEADER", start, guards);
            } else if (matches(start + 4, "InputRoot", ".", "SOAP")
                    || matches(start + 4, "LocalEnvironment")) {
                remove("MANUAL", start, guards);
            }
            return;
        }
        remove("MANUAL", start, guards);
    }

    private void retainLocal(int start, List<String> guards) {
        localEffects++;
        event("LOCAL", start, text(start, index), guards);
    }

    private void retainEnvironment(int start, List<String> guards) {
        environmentEffects++;
        event("WORKSPACE", start, text(start, index), guards);
    }

    private boolean environmentPath(int start) {
        return matches(start, "Environment") || environmentReferences.contains(referenceName(start));
    }

    private String referenceName(int start) {
        String name = token(start).text();
        return name.startsWith("\"") ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name;
    }

    private boolean headerOperation(int start) {
        if (matches(start, "SET")) {
            return headerPath(start + 1);
        }
        if (matches(start, "DELETE", "FIELD")) {
            return headerPath(start + 2);
        }
        if (matches(start, "CREATE", "FIELD")) {
            return headerPath(start + 2);
        }
        if (matches(start, "CREATE") && matches(start + 2, "OF")) {
            if (headerPath(start + 3)) {
                return true;
            }
            if (matches(start + 3, "OutputRoot", "DOMAIN")) {
                String domain = token(start + 5).text();
                return domain.length() > 2 && domain.startsWith("'")
                        && HEADERS.contains(domain.substring(1, domain.length() - 1));
            }
        }
        return false;
    }

    private boolean headerPath(int start) {
        return headerReferences.contains(token(start).text())
                || ((matches(start, "OutputRoot", ".") || matches(start, "InputRoot", "."))
                && HEADERS.contains(token(start + 2).text()));
    }

    private void statementEnd() {
        int start = index;
        while (!at(";")) {
            if (index > start && !matches(index - 1, ".") && !matches(index - 1, ":")
                    && (at("SET") || at("PROPAGATE") || at("CALL") || at("RETURN") || at("THROW") || at("RESIGNAL"))) {
                throw token(index).error("missing ';' before " + token(index).text());
            }
            step();
        }
        index++;
    }

    private void remove(String kind, int start, List<String> guards) {
        event(kind, start, text(start, index), guards);
        erase(start, index);
    }

    private void reject(int start, String reason, List<String> guards) {
        event("UNSAFE", start, reason, guards);
        unsafe = true;
    }

    private void event(String kind, int start, String statement, List<String> guards) {
        event(kind, start, statement, guards, "");
    }

    private void event(String kind, int start, String statement, List<String> guards, String detail) {
        var token = token(start);
        events.add(new Event(kind, token.line(), token.column(), statement, guards, detail));
    }

    private void erase(int start, int end) {
        int limit = token(end - 1).end();
        for (int i = token(start).start(); i < limit; i++) {
            if (projected[i] != '\n' && projected[i] != '\r') {
                projected[i] = ' ';
            }
        }
    }

    private String text(int start, int end) {
        return source.substring(token(start).start(), token(end - 1).end());
    }

    private static List<String> plus(List<String> path, String condition) {
        var result = new ArrayList<>(path);
        result.add(condition);
        return List.copyOf(result);
    }

    private boolean contains(int start, String... words) {
        for (int i = start; i + words.length <= index; i++) {
            if (matches(i, words)) {
                return true;
            }
        }
        return false;
    }

    private boolean matches(int start, String... words) {
        for (int i = 0; i < words.length; i++) {
            if (!token(start + i).text().equalsIgnoreCase(words[i])) {
                return false;
            }
        }
        return true;
    }

    private boolean at(String... words) {
        return matches(index, words);
    }

    private void expect(String... words) {
        if (!at(words)) {
            String actual = token(index).text();
            String found = actual.matches("[A-Za-z_][A-Za-z_0-9]*") ? ", found " + actual : "";
            throw token(index).error("expected " + String.join(" ", words) + found);
        }
        index += words.length;
    }

    private void name() {
        if (!token(index).text().matches("[A-Za-z_][A-Za-z_0-9]*")) {
            throw token(index).error("expected name");
        }
        index++;
    }

    private void step() {
        if (at("")) {
            throw token(index).error("unexpected end of source");
        }
        index++;
    }

    private Token token(int position) {
        return tokens.get(Math.max(0, Math.min(position, tokens.size() - 1)));
    }
}
