package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;

public final class EsqlDraftPlanner {

    public record Region(Position start, int endLine, String construct, List<Statement> statements, String todo) {
        public Region {
            statements = List.copyOf(statements);
        }

        public boolean manual() {
            return todo != null;
        }

        public Region manual(String reason) {
            return new Region(start, endLine, construct, List.of(), reason);
        }

        public String location() {
            return start.line() + ":" + start.column() + (endLine == start.line() ? "" : "-" + endLine);
        }
    }

    private record Declaration(String name, String source, boolean reference) {
    }

    private static final String HEADER = "CREATE COMPUTE MODULE Draft CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n";
    private static final Set<String> OPERATORS = Set.of("SET", "DECLARE", "IF", "CASE", "BEGIN", "WHILE",
            "FOR", "REPEAT", "LOOP", "CALL", "PROPAGATE", "RETURN", "THROW", "RESIGNAL", "EVAL",
            "CREATE", "DELETE", "MOVE", "ATTACH", "DETACH", "INSERT", "UPDATE", "PASSTHRU",
            "COMMIT", "ROLLBACK", "LOG", "LEAVE", "ITERATE");
    private static final Set<String> EXITS = Set.of("RETURN", "PROPAGATE", "THROW", "RESIGNAL", "EVAL");

    private final String source;
    private final List<Token> tokens;
    private final EsqlRoutineIndex index;
    private final List<Declaration> declarations = new ArrayList<>();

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
                chapters.add(region(start, end, construct, List.of(), instruction(construct)));
                forgetChangedReferences(start, end);
                if (mayExit(start, end)) {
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
        if (kind.equals("DECLARE") && at(start + 2, "REFERENCE")
                && (at(start + 4, "ENVIRONMENT") || contains(start, end, "["))) {
            return null;
        }
        try {
            var preamble = new StringBuilder(HEADER);
            for (var declaration : declarations) {
                preamble.append(declaration.source()).append('\n');
            }
            String snippet = snippet(start, end);
            var program = EsqlMapStructParser.parse(preamble + snippet + "\nEND; END MODULE;", true);
            if (kind.equals("DECLARE") && program.statements().isEmpty()) {
                declarations.add(new Declaration(tokens.get(start + 1).text(), snippet, at(start + 2, "REFERENCE")));
                return List.of();
            }
            return !program.statements().isEmpty() && program.statements().stream().allMatch(EsqlDraftPlanner::pure)
                    ? program.statements() : null;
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

    private void forgetChangedReferences(int start, int end) {
        if (contains(start, end, "MOVE") || contains(start, end, "CREATE") && contains(start, end, "AS")
                || contains(start, end, "DETACH") || contains(start, end, "DELETE")) {
            declarations.removeIf(Declaration::reference);
        } else if (contains(start, end, "CALL")) {
            for (int i = start + 1; i < end - 1; i++) {
                if ((at(i - 1, "(") || at(i - 1, ",")) && (at(i + 1, ")") || at(i + 1, ","))) {
                    String argument = tokens.get(i).text();
                    if (declarations.stream().anyMatch(d -> d.reference() && d.name().equals(argument))) {
                        declarations.removeIf(Declaration::reference);
                        break;
                    }
                }
            }
        }
    }

    private boolean mayExit(int start, int end) {
        for (int i = start; i < end; i++) {
            if (!at(i - 1, ".") && (EXITS.contains(word(i)) || at(i, "DECLARE")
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
            case "PROPAGATE", "RETURN", "THROW", "RESIGNAL" -> "Handle this control boundary outside the automatic field mapping.";
            case "DECLARE", "MOVE" -> "Restore the variable or reference semantics before using dependent fields.";
            case "SET", "SET VALUE" -> "Translate the original assignment, its inputs, and null/field semantics.";
            default -> "Transfer this ESQL operation and its effects explicitly.";
        };
    }
}
