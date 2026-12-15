package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;

public final class EsqlDraftPlanner {

    public record Region(Position start, int endLine, String construct, List<Statement> statements, String todo,
                         boolean continuation, boolean resetOutput) {
        public Region(Position start, int endLine, String construct, List<Statement> statements, String todo) {
            this(start, endLine, construct, statements, todo, false, false);
        }

        public Region {
            statements = List.copyOf(statements);
        }

        public boolean manual() {
            return todo != null;
        }

        public Region manual(String reason) {
            return new Region(start, endLine, construct, List.of(), reason, continuation, resetOutput);
        }

        public String location() {
            return start.line() + ":" + start.column() + (endLine == start.line() ? "" : "-" + endLine);
        }
    }

    private static final Set<String> OPERATORS = Set.of("SET", "DECLARE", "IF", "CASE", "BEGIN", "WHILE",
            "FOR", "REPEAT", "LOOP", "CALL", "PROPAGATE", "RETURN", "THROW", "RESIGNAL", "EVAL",
            "CREATE", "DELETE", "MOVE", "ATTACH", "DETACH", "INSERT", "UPDATE", "PASSTHRU",
            "COMMIT", "ROLLBACK", "LOG", "LEAVE", "ITERATE");
    private static final Set<String> EXITS = Set.of("RETURN", "THROW", "RESIGNAL");

    private final String source;
    private final List<Token> tokens;
    private final EsqlRoutineIndex index;
    private final Map<String, Path> aliases = new HashMap<>();
    private final Map<String, String> namespaces = new HashMap<>();
    private final Set<String> references = new HashSet<>();

    private EsqlDraftPlanner(String source) {
        this.source = source;
        tokens = new EsqlFlowTokens(source).scan();
        index = EsqlRoutineIndex.scan(tokens);
    }

    public static List<Region> plan(String source) {
        try {
            return new EsqlDraftPlanner(source).plan();
        } catch (EsqlFlowTokens.Failure e) {
            return List.of(new Region(new Position(1, 1), lastLine(source), "Main", List.of(),
                    "Confirm statement boundaries before transferring this ESQL file; stopped at "
                            + e.location().line() + ":" + e.location().column() + "."));
        }
    }

    private List<Region> plan() {
        var entries = index.routines().stream().filter(EsqlRoutineIndex.Routine::isMain).toList();
        if (entries.size() != 1 || !at(entries.getFirst().module() + 1, "COMPUTE")) {
            return List.of(new Region(new Position(1, 1), lastLine(source), "Main", List.of(),
                    "Select a single Compute Main before transferring this file."));
        }
        var main = entries.getFirst();
        if (!at(main.bodyStart(), "BEGIN") || !at(main.bodyEnd() - 1, "END")
                || at(main.bodyStart() + 1, "ATOMIC")) {
            return List.of(region(main.start(), main.end(), "Main", List.of(),
                    "Transfer the body of Main manually; no separable ordinary BEGIN/END body was found."));
        }

        readModuleNamespaces(main);
        var chapters = new ArrayList<Region>();
        int limit = main.bodyEnd() - 1;
        for (int start = main.bodyStart() + 1; start < limit;) {
            int operator = at(start + 1, ":") ? start + 2 : start;
            String kind = word(operator);
            if (!OPERATORS.contains(kind)) {
                chapters.add(region(start, limit, "Unverified block", List.of(),
                        "Review the rest of Main as one block; its statement boundaries are not known."));
                break;
            }
            int end;
            try {
                end = index.statementEnd(start, main, limit);
            } catch (EsqlFlowTokens.Failure e) {
                chapters.add(region(start, limit, kind, List.of(),
                        "Review the rest of Main; this statement could not be separated safely."));
                break;
            }
            if (kind.equals("RETURN") && end == limit && (at(operator + 1, "TRUE") || at(operator + 1, "FALSE"))
                    && at(operator + 2, ";")) {
                break;
            }

            var supported = statements(start, end, kind);
            if (supported != null) {
                if (!supported.isEmpty()) {
                    chapters.add(region(start, end, kind, supported, null));
                }
            } else {
                String construct = kind.equals("SET") && contains(start, end, "VALUE", "=") ? "SET VALUE" : kind;
                boolean resetOutput = replacesOutput(operator);
                boolean continuation = !EXITS.contains(kind) && mayExit(operator, end);
                var token = tokens.get(start);
                chapters.add(new Region(new Position(token.line(), token.column()), tokens.get(end - 1).line(),
                        construct, List.of(), instruction(construct), continuation, resetOutput));
                forgetChangedReferences(operator, end, main.module());
                if (EXITS.contains(kind)) {
                    if (end < limit) {
                        chapters.add(region(end, limit, "After control boundary", List.of(),
                                "Transfer the remaining branch or document separately; executing it unconditionally changes ESQL behavior."));
                    }
                    break;
                }
            }
            start = end;
        }
        return List.copyOf(chapters);
    }

    private void readModuleNamespaces(EsqlRoutineIndex.Routine main) {
        for (int i = 0; i < main.module(); i++) {
            var routine = index.at(i);
            if (routine != null) {
                i = routine.end() - 1;
            } else if (at(i, "DECLARE") && at(i + 2, "NAMESPACE") && at(i + 4, ";")) {
                statements(i, i + 5, "DECLARE");
            }
        }
        for (int start = main.module() + 4; start < main.start();) {
            var routine = index.at(start);
            if (routine != null) {
                start = routine.end();
            } else if (at(start, "DECLARE")) {
                int end = index.statementEnd(start, main, main.start());
                if (at(start + 2, "NAMESPACE")) {
                    statements(start, end, "DECLARE");
                }
                start = end;
            } else {
                break;
            }
        }
    }

    private List<Statement> statements(int start, int end, String kind) {
        if (!kind.equals("SET") && !kind.equals("IF") && !kind.equals("DECLARE")) {
            return null;
        }
        if (kind.equals("DECLARE") && !at(start + 2, "NAMESPACE") && !at(start + 2, "REFERENCE")) {
            return null;
        }
        if (kind.equals("DECLARE") && at(start + 2, "REFERENCE")) {
            String name = tokens.get(start + 1).text();
            references.add(name);
            if (at(start + 4, "ENVIRONMENT") || contains(start, end, "[")) {
                return null;
            }
            if (end == start + 8 && at(start + 3, "TO") && at(start + 5, ".")
                    && at(start + 6, "XMLNSC") && (at(start + 4, "INPUTROOT") || at(start + 4, "OUTPUTROOT"))) {
                Root root = at(start + 4, "INPUTROOT") ? Root.INPUT : Root.OUTPUT;
                aliases.put(name, new Path(root, List.of()));
                return List.of();
            }
        }
        try {
            var result = EsqlMapStructParser.draftStatements(snippet(start, end), aliases, namespaces);
            return result.stream().allMatch(EsqlDraftPlanner::pure) ? result : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean pure(Statement statement) {
        return switch (statement) {
            case Assign assign -> assign.target().root() == Root.OUTPUT && pure(assign.value());
            case Branch branch -> pure(branch.left()) && pure(branch.right())
                    && branch.whenTrue().stream().allMatch(EsqlDraftPlanner::pure)
                    && branch.whenFalse().stream().allMatch(EsqlDraftPlanner::pure);
            default -> false;
        };
    }

    private static boolean pure(Value value) {
        return switch (value) {
            case Text ignored -> true;
            case Read read -> read.path().root() == Root.INPUT;
            case Coalesce coalesce -> pure(coalesce.primary());
            default -> false;
        };
    }

    private boolean replacesOutput(int start) {
        boolean delete = at(start, "DELETE") && at(start + 1, "FIELD");
        int path = start + (delete ? 2 : 1);
        return (delete || at(start, "SET")) && at(path, "OUTPUTROOT") && at(path + 1, ".")
                && at(path + 2, "XMLNSC") && at(path + 3, delete ? ";" : "=");
    }

    private void forgetChangedReferences(int start, int end, int module) {
        for (int i = start; i < end - 1; i++) {
            if (at(i - 1, ".") || at(i - 1, ":")) {
                continue;
            }
            if (replacesOutput(i)) {
                aliases.values().removeIf(path -> path.root() == Root.OUTPUT);
            } else if (at(i, "MOVE")) {
                aliases.remove(tokens.get(i + 1).text());
            } else if (at(i, "CREATE")) {
                int as = until(i + 1, end, "AS");
                if (at(as, "AS") && as + 1 < end) {
                    String name = tokens.get(as + 1).text();
                    Path path = i == start && at(i + 1, "FIELD") && as + 3 == end
                            ? staticPath(i + 2, as) : null;
                    if (path != null && references.contains(name)) {
                        aliases.put(name, path);
                    } else {
                        aliases.remove(name);
                    }
                }
            } else if (at(i, "DELETE") && at(i + 1, "FIELD") || at(i, "DETACH")) {
                int target = i + (at(i, "DELETE") ? 2 : 1);
                int stop = until(target, end, ";");
                var deleted = staticPath(target, stop);
                if (deleted != null) {
                    aliases.values().removeIf(path -> within(path, deleted));
                } else if (target < stop) {
                    aliases.remove(tokens.get(target).text());
                }
            } else if (at(i, "CALL")) {
                forgetOutParameters(i + 1, end, module);
            }
        }
    }

    private Path staticPath(int start, int end) {
        if (start >= end) {
            return null;
        }
        try {
            return EsqlMapStructParser.draftPath(snippet(start, end), aliases, namespaces);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private int until(int start, int end, String word) {
        int i = start;
        while (i < end && !at(i, ";") && !at(i, word)) {
            i++;
        }
        return i;
    }

    private static boolean within(Path path, Path parent) {
        int length = parent.segments().size();
        return path.root() == parent.root() && path.segments().size() >= length
                && path.segments().subList(0, length).equals(parent.segments());
    }

    private void forgetOutParameters(int start, int end, int module) {
        var call = index.callAt(start);
        if (call == null) {
            return;
        }
        var routine = index.resolve(call, module);
        int depth = 0;
        int argument = call.arguments() + 1;
        int ordinal = 0;
        for (int i = argument; i < end; i++) {
            if (depth == 0 && (at(i, ",") || at(i, ")"))) {
                if (i == argument + 1 && index.mayWriteArgument(routine, ordinal)) {
                    aliases.remove(tokens.get(argument).text());
                }
                if (at(i, ")")) {
                    break;
                }
                ordinal++;
                argument = i + 1;
            } else if (at(i, "(") || at(i, "[")) {
                depth++;
            } else if (at(i, ")") || at(i, "]")) {
                depth--;
            }
        }
    }

    private boolean mayExit(int start, int end) {
        for (int i = start; i < end; i++) {
            if (!at(i - 1, ".") && !at(i - 1, ":") && (EXITS.contains(word(i)) || at(i, "EVAL") || at(i, "DECLARE")
                    && (at(i + 1, "EXIT") || at(i + 1, "CONTINUE")) && at(i + 2, "HANDLER"))) {
                return true;
            }
        }
        return false;
    }

    private boolean contains(int start, int end, String... sequence) {
        for (int i = start; i + sequence.length <= end; i++) {
            int count = 0;
            while (count < sequence.length && at(i + count, sequence[count])) {
                count++;
            }
            if (count == sequence.length) {
                return true;
            }
        }
        return false;
    }

    private Region region(int start, int end, String kind, List<Statement> statements, String todo) {
        var token = tokens.get(start);
        return new Region(new Position(token.line(), token.column()), tokens.get(end - 1).line(), kind, statements, todo);
    }

    private String snippet(int start, int end) {
        return source.substring(tokens.get(start).start(), tokens.get(end - 1).end());
    }

    private boolean at(int offset, String expected) {
        return expected.equals(word(offset));
    }

    private String word(int offset) {
        return offset < 0 || offset >= tokens.size() ? "" : tokens.get(offset).text().toUpperCase(Locale.ROOT);
    }

    private static int lastLine(String source) {
        return Math.max(1, (int) source.lines().count());
    }

    private static String instruction(String construct) {
        return switch (construct) {
            case "CALL" -> "Implement the routine and its effects on the XML or working values.";
            case "IF", "CASE" -> "Implement the original condition, branches and any early exit without flattening them.";
            case "FOR", "WHILE", "REPEAT", "LOOP" -> "Implement the loop and preserve the order of collection items.";
            case "PROPAGATE" -> "Handle delivery and output-tree lifetime separately; execution continues.";
            case "RETURN", "THROW", "RESIGNAL" -> "Handle this control boundary outside the automatic field mapping.";
            case "DECLARE", "MOVE" -> "Restore the variable or reference semantics before using dependent fields.";
            case "SET", "SET VALUE" -> "Translate the original assignment, its inputs, and null/field semantics.";
            default -> "Transfer this ESQL operation and its effects explicitly.";
        };
    }
}
