package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;

public final class EsqlMappingGapInventory {

    public enum Kind {
        ROW, SELECT_DATABASE, SELECT_TREE, SELECT, FIELD_VALUE, STRING_FUNCTION,
        INDEXED_WRITE, CALL, REFERENCE_MOVE
    }

    public record Candidate(Kind kind, Position position) {
    }

    public record Result(List<Candidate> candidates, Position unreadableFrom) {
        public Result {
            candidates = List.copyOf(candidates);
        }
    }

    private static final Set<String> STRING_FUNCTIONS = Set.of("SUBSTRING", "TRANSLATE", "TRIM",
            "UPPER", "LOWER", "REPLACE", "OVERLAY", "POSITION");
    private static final Set<String> STATEMENT_BOUNDARIES = Set.of("", ";", "BEGIN", "THEN", "ELSE", "DO",
            "REPEAT", "LOOP", ":");

    private EsqlMappingGapInventory() {
    }

    public static Result scan(String source) {
        List<Token> tokens;
        Position unreadableFrom = null;
        try {
            tokens = new EsqlFlowTokens(source).scan();
        } catch (EsqlFlowTokens.Failure e) {
            var stop = e.location();
            unreadableFrom = position(stop);
            tokens = new EsqlFlowTokens(source.substring(0, stop.start())).scan();
        }
        var result = new ArrayList<Candidate>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (at(tokens, i - 1, ".") || at(tokens, i - 1, "END")) {
                continue;
            }
            String word = word(tokens, i);
            switch (word) {
                case "DECLARE" -> {
                    if (at(tokens, i + 2, "ROW") && statementStart(tokens, i)) {
                        result.add(candidate(Kind.ROW, tokens.get(i)));
                    }
                }
                case "SELECT" -> result.add(candidate(selectKind(tokens, i), tokens.get(i)));
                case "VALUE" -> {
                    if (at(tokens, i + 1, "=") && !at(tokens, i - 1, ":") && withinSetTarget(tokens, i)) {
                        result.add(candidate(Kind.FIELD_VALUE, tokens.get(i)));
                    }
                }
                case "SET" -> {
                    if (statementStart(tokens, i) && hasIndexedWrite(tokens, i)) {
                        result.add(candidate(Kind.INDEXED_WRITE, tokens.get(i)));
                    }
                }
                case "CALL", "MOVE" -> {
                    if (statementStart(tokens, i)) {
                        result.add(candidate("CALL".equals(word) ? Kind.CALL : Kind.REFERENCE_MOVE, tokens.get(i)));
                    }
                }
                default -> {
                    if (STRING_FUNCTIONS.contains(word) && at(tokens, i + 1, "(") && !at(tokens, i - 1, ":")) {
                        result.add(candidate(Kind.STRING_FUNCTION, tokens.get(i)));
                    }
                }
            }
        }
        return new Result(result, unreadableFrom);
    }

    private static Kind selectKind(List<Token> tokens, int start) {
        int depth = 0;
        for (int i = start + 1; i < Math.min(tokens.size() - 1, start + 256); i++) {
            if (at(tokens, i, ";")) {
                break;
            }
            if (at(tokens, i, "(")) {
                depth++;
            } else if (at(tokens, i, ")")) {
                if (--depth < 0) {
                    break;
                }
            } else if (depth == 0 && at(tokens, i, "FROM")) {
                return at(tokens, i + 1, "DATABASE") && at(tokens, i + 2, ".")
                        ? Kind.SELECT_DATABASE : Kind.SELECT_TREE;
            }
        }
        return Kind.SELECT;
    }

    private static boolean withinSetTarget(List<Token> tokens, int start) {
        for (int i = start - 1; i >= Math.max(0, start - 128); i--) {
            if (at(tokens, i, ";") || at(tokens, i, "=")) {
                return false;
            }
            if (at(tokens, i, "SET") && statementStart(tokens, i)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasIndexedWrite(List<Token> tokens, int start) {
        for (int i = start + 1; i < Math.min(tokens.size(), start + 128); i++) {
            if (at(tokens, i, ";") || at(tokens, i, "=")) {
                return false;
            }
            if (at(tokens, i, "[")) {
                return true;
            }
        }
        return false;
    }

    private static boolean statementStart(List<Token> tokens, int i) {
        return STATEMENT_BOUNDARIES.contains(word(tokens, i - 1))
                && !(at(tokens, i - 2, ".") || at(tokens, i - 2, "END"));
    }

    private static Candidate candidate(Kind kind, Token token) {
        return new Candidate(kind, position(token));
    }

    private static Position position(Token token) {
        return new Position(token.line(), token.column());
    }

    private static boolean at(List<Token> tokens, int i, String expected) {
        return expected.equals(word(tokens, i));
    }

    private static String word(List<Token> tokens, int i) {
        return i < 0 || i >= tokens.size() ? "" : tokens.get(i).text().toUpperCase(Locale.ROOT);
    }
}
