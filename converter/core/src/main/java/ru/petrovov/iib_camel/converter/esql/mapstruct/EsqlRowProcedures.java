package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlRoutineIndex.Routine;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class EsqlRowProcedures {

    private static final Set<String> NON_QUERY_WORDS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "INTO",
        "CREATE", "ALTER", "DROP", "TRUNCATE", "CALL", "EXEC", "EXECUTE", "COMMIT", "ROLLBACK", "GRANT",
        "REVOKE", "LOCK", "COPY", "REPLACE");

    private final List<Token> tokens;
    private final Set<String> inputs = new HashSet<>();
    private final Set<String> declared = new HashSet<>();
    private int index;
    private String sqlName;
    private String sqlBase;
    private String row;
    private String collection;

    private EsqlRowProcedures(List<Token> tokens) {
        this.tokens = tokens;
    }

    static boolean supports(List<Token> tokens, Routine routine) {
        return inputs(tokens, routine) > 0;
    }

    static int inputs(List<Token> tokens, Routine routine) {
        if (routine == null || !routine.kind().equals("PROCEDURE")) {
            return -1;
        }
        try {
            return new EsqlRowProcedures(tokens.subList(routine.start() + 4, routine.end())).parse();
        } catch (EsqlFlowTokens.Failure ignored) {
            return -1;
        }
    }

    private int parse() {
        do {
            expect("IN");
            inputs.add(declare());
            accept("CONSTANT");
            characterType();
            expect(",");
        } while (peek().equalsIgnoreCase("IN"));
        expect("INOUT");
        String output = declare();
        expect("REFERENCE", ")", "BEGIN");

        expect("DECLARE");
        String first = declare();
        if (accept("ROW")) {
            row = first;
            expect(";");
        } else {
            sqlName = first;
            characterType();
            if (!accept(";")) {
                sqlBase = literal();
                expect(";");
            }
            expect("DECLARE");
            row = declare();
            expect("ROW", ";");
            if (sqlBase == null) {
                expect("SET");
                reference(sqlName);
                expect("=");
                sqlBase = literal();
                expect(";");
            }
        }

        if (accept("CASE")) {
            require(inputs.contains(identifier()));
            expect("WHEN");
            do {
                literal();
                expect("THEN");
                selection();
            } while (accept("WHEN"));
            if (accept("ELSE")) {
                selection();
            }
            expect("END", "CASE", ";");
        } else {
            selection();
        }
        expect("SET");
        reference(output);
        expect("=");
        reference(row);
        expect(".");
        reference(collection);
        expect("[", "1", "]", ";", "END", ";");
        require(index == tokens.size());
        return inputs.size();
    }

    private void selection() {
        expect("SET");
        reference(row);
        expect(".");
        if (collection == null) {
            collection = identifier();
        } else {
            reference(collection);
        }
        expect("[", "]", "=", "PASSTHRU", "(");
        var query = new StringBuilder();
        if (sqlName != null) {
            reference(sqlName);
            query.append(sqlBase);
        } else {
            query.append(literal());
        }
        while (accept("|")) {
            expect("|");
            query.append(literal());
        }
        expect("TO", "Database", ".");
        identifier();
        expect("VALUES", "(");
        int arguments = 0;
        do {
            require(inputs.contains(identifier()));
            arguments++;
        } while (accept(","));
        expect(")", ")", ";");
        checkQueryShape(query.toString(), arguments);
    }

    private void checkQueryShape(String query, int arguments) {
        var words = new EsqlFlowTokens(query).scan();
        require(words.getFirst().text().equalsIgnoreCase("SELECT"));
        int parameters = 0;
        for (int i = 1; i < words.size() - 1; i++) {
            String word = words.get(i).text().toUpperCase(Locale.ROOT);
            require(!NON_QUERY_WORDS.contains(word));
            require(!word.equals(";") || i == words.size() - 2);
            if (word.equals("?")) {
                parameters++;
            }
        }
        require(parameters == arguments);
    }

    private String declare() {
        String name = identifier();
        require(declared.add(name));
        return name;
    }

    private void characterType() {
        require(accept("CHARACTER") || accept("CHAR"));
    }

    private void reference(String name) {
        require(identifier().equals(name));
    }

    private String identifier() {
        String text = peek();
        require(text.matches("[A-Za-z_][A-Za-z_0-9]*"));
        index++;
        return text;
    }

    private String literal() {
        String text = peek();
        require(text.startsWith("'"));
        index++;
        return text.substring(1, text.length() - 1).replace("''", "'");
    }

    private String peek() {
        return index < tokens.size() ? tokens.get(index).text() : "";
    }

    private boolean accept(String word) {
        if (!word.equalsIgnoreCase(peek())) {
            return false;
        }
        index++;
        return true;
    }

    private void expect(String... words) {
        for (var word : words) {
            require(accept(word));
        }
    }

    private void require(boolean valid) {
        if (!valid) {
            throw tokens.get(Math.min(index, tokens.size() - 1)).error("Unsupported row procedure");
        }
    }
}
