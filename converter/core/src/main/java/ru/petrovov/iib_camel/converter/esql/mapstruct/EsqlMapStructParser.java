package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;

import java.util.*;
import java.util.regex.Pattern;

public final class EsqlMapStructParser {

    private static final Pattern XML_LOCAL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final Set<String> SYNTAX_WORDS = Set.of(
            "BEGIN", "BOOLEAN", "COMPUTE", "CREATE", "DECLARE", "ELSE", "ELSEIF", "END",
            "FALSE", "FUNCTION", "IF", "MODULE", "NAMESPACE", "NULL", "REFERENCE",
            "RETURN", "RETURNS", "SET", "THEN", "TO", "TRUE");
    private static final int MAX_BRANCH_DEPTH = 128;

    private EsqlMapStructParser() {
    }

    public static Program parse(String source) {
        return parse(source, false);
    }

    public static Program parse(String source, boolean payloadMode) {
        Objects.requireNonNull(source, "source");
        if (payloadMode) {
            return new Parser(source, true).parse();
        }
        var expanded = EsqlRoutineExpansion.expandMapped(source, false);
        return new Parser(EsqlRoutineExpansion.mainOnly(expanded.text()), false, expanded).parse();
    }

    static Program parsePayload(String source, EsqlRoutineExpansion.Expanded expanded) {
        return new Parser(source, true, expanded).parse();
    }

    record Prefix(Program program, int loopOffset, Map<String, Path> aliases, Map<String, String> namespaces,
                  Map<String, String> strings, Set<String> rows, Set<String> rowValues,
                  Map<String, String> environmentAliases, int nextSlot) {
    }

    static Prefix beforeLoop(String source, EsqlRoutineExpansion.Expanded expanded) {
        var parser = new Parser(source, true, expanded);
        var name = parser.header();
        var statements = parser.statements(0, true, true);
        if (!parser.current.is("FOR") && !parser.current.is("REPEAT")) {
            throw error(parser.current.position(), "Expected a top-level loop after database lookups");
        }
        return new Prefix(new Program(name, statements), parser.lexer.index - parser.current.text().length(),
                parser.aliases, parser.namespaces, parser.stringVariables, parser.rows, parser.rowValues,
                parser.environmentAliases, parser.nextSlot);
    }

    static List<Statement> draftStatements(String source, Map<String, Path> aliases, Map<String, String> namespaces) {
        var parser = draftParser(source, aliases, namespaces);
        var result = new ArrayList<Statement>();
        if (parser.current.is("SET")) {
            result.add(parser.assignment());
        } else if (parser.current.is("IF")) {
            result.add(parser.branch(0));
        } else {
            parser.declaration(result);
        }
        parser.expect(Kind.EOF, "end of draft statement");
        if (result.isEmpty()) {
            aliases.putAll(parser.aliases);
            namespaces.putAll(parser.namespaces);
        }
        return result;
    }

    static Path draftPath(String source, Map<String, Path> aliases, Map<String, String> namespaces) {
        var parser = draftParser(source, aliases, namespaces);
        var path = parser.path();
        parser.expect(Kind.EOF, "end of draft path");
        return path;
    }

    private static Parser draftParser(String source, Map<String, Path> aliases, Map<String, String> namespaces) {
        var parser = new Parser(source, true);
        parser.aliases.putAll(aliases);
        parser.namespaces.putAll(namespaces);
        return parser;
    }

    private static IllegalArgumentException error(Position position, String reason) {
        return new IllegalArgumentException(
                "ESQL %d:%d: %s".formatted(position.line(), position.column(), reason));
    }

    private enum Kind {
        WORD, QUOTED_NAME, STRING, NUMBER, STAR, CONCAT, DOT, COLON, EQUAL, LPAREN, RPAREN, COMMA, SEMICOLON, EOF
    }

    private record Token(Kind kind, String text, Position position) {

        boolean is(String word) {
            return kind == Kind.WORD && text.equalsIgnoreCase(word);
        }
    }

    private static final class Parser {

        private final Lexer lexer;
        private final boolean payloadMode;
        private final Map<String, String> namespaces = new HashMap<>();
        private final Map<String, Path> aliases = new HashMap<>();
        private Map<String, String> environmentAliases = new HashMap<>();
        private Map<String, String> stringVariables = new HashMap<>();
        private final Set<String> rows = new java.util.HashSet<>();
        private final Set<String> rowValues = new java.util.HashSet<>();
        private int expressionDepth;
        private int nextSlot;
        private int nextString;
        private Token current;

        Parser(String source, boolean payloadMode) {
            this(source, payloadMode, new EsqlRoutineExpansion.Expanded(source));
        }

        Parser(String source, boolean payloadMode, EsqlRoutineExpansion.Expanded expanded) {
            lexer = new Lexer(source, expanded);
            this.payloadMode = payloadMode;
            current = lexer.next();
        }

        private String header() {
            while (current.is("DECLARE")) {
                declaration(null);
            }
            expect("CREATE");
            expect("COMPUTE");
            expect("MODULE");
            String moduleName = variableName().text();
            while (current.is("DECLARE")) {
                declaration(null);
            }
            expect("CREATE");
            expect("FUNCTION");
            expect("Main");
            expect(Kind.LPAREN, "'('");
            expect(Kind.RPAREN, "')'");
            expect("RETURNS");
            expect("BOOLEAN");
            expect("BEGIN");
            return moduleName;
        }

        Program parse() {
            var moduleName = header();
            List<Statement> statements = statements(0, true, false);
            if (!payloadMode || current.is("RETURN")) {
                expect("RETURN");
                if (!payloadMode || !accept("FALSE")) {
                    expect("TRUE");
                }
                expect(Kind.SEMICOLON, "';'");
            }
            expect("END");
            expect(Kind.SEMICOLON, "';'");
            expect("END");
            expect("MODULE");
            expect(Kind.SEMICOLON, "';'");
            expect(Kind.EOF, "end of source");
            return new Program(moduleName, statements);
        }

        private Token declarationName() {
            Token name = variableName();
            if (rows.contains(name.text()) || namespaces.containsKey(name.text()) || aliases.containsKey(name.text())
                    || environmentAliases.containsKey(name.text()) || stringVariables.containsKey(name.text())
                    || name.is("InputRoot") || name.is("OutputRoot")
                    || (payloadMode && (name.is("Environment") || name.is("COALESCE") || name.is("THE")))) {
                throw error(name.position(), "duplicate or reserved declaration name '" + name.text() + "'");
            }
            return name;
        }

        private void declaration(List<Statement> statements) {
            Position position = expect("DECLARE").position();
            Token name = declarationName();
            if (accept("NAMESPACE")) {
                String uri = expect(Kind.STRING, "a namespace URI string").text();
                expect(Kind.SEMICOLON, "';'");
                namespaces.put(name.text(), uri);
            } else if (statements != null && payloadMode && accept("ROW")) {
                rows.add(name.text());
                expect(Kind.SEMICOLON, "';'");
            } else if (statements != null && acceptStringType()) {
                declareString(name, position, statements);
            } else if (statements != null && accept("REFERENCE")) {
                expect("TO");
                if (environmentHead()) {
                    bind(name, position, statements);
                    return;
                }
                Path path = path();
                expect(Kind.SEMICOLON, "';'");
                aliases.put(name.text(), path);
            } else {
                throw error(current.position(), statements == null
                        ? "only NAMESPACE declarations are supported outside Main"
                        : payloadMode ? "only NAMESPACE, REFERENCE, ROW and CHARACTER declarations are supported here"
                        : "only NAMESPACE and REFERENCE declarations are supported here");
            }
        }

        private List<Statement> statements(int depth, boolean topLevel, boolean stopAtLoop) {
            List<Statement> result = new ArrayList<>();
            while (!current.is("END") && !(topLevel ? current.is("RETURN") : current.is("ELSE") || current.is("ELSEIF"))) {
                if (stopAtLoop && (current.is("FOR") || current.is("REPEAT"))) {
                    break;
                } else if (current.is("SET")) {
                    result.add(assignment());
                } else if (current.is("IF")) {
                    result.add(branch(depth));
                } else if (payloadMode && current.is("CALL")) {
                    result.add(rowProcedure());
                } else if (payloadMode && current.is("CREATE")) {
                    result.add(createField());
                } else if (topLevel && (payloadMode || result.isEmpty()) && current.is("DECLARE")) {
                    declaration(result);
                } else if (!topLevel && payloadMode && current.is("DECLARE")) {
                    branchDeclaration(result);
                } else {
                    throw error(current.position(), "expected SET or IF, found " + describe(current));
                }
            }
            return List.copyOf(result);
        }

        private void branchDeclaration(List<Statement> statements) {
            Position position = expect("DECLARE").position();
            Token name = declarationName();
            if (acceptStringType()) {
                declareString(name, position, statements);
                return;
            }
            expect("REFERENCE");
            expect("TO");
            bind(name, position, statements);
        }

        private boolean acceptStringType() {
            return payloadMode && (accept("CHARACTER") || accept("CHAR"));
        }

        private void declareString(Token name, Position position, List<Statement> statements) {
            Value initial = current.kind() == Kind.SEMICOLON ? new NullValue() : nullableValue();
            expect(Kind.SEMICOLON, "';'");
            var symbol = "esqlLocal" + nextString++;
            stringVariables.put(name.text(), symbol);
            statements.add(new DeclareString(position, symbol, initial));
        }

        private void bind(Token name, Position position, List<Statement> statements) {
            EnvironmentPath target = environmentPath(true);
            expect(Kind.SEMICOLON, "';'");
            String slot = "e" + nextSlot++;
            environmentAliases.put(name.text(), slot);
            statements.add(new EnvironmentBind(position, slot, target));
        }

        private EnvironmentCreate createField() {
            Position position = expect("CREATE").position();
            expect("FIELD");
            EnvironmentPath target = environmentPath(false);
            String alias = null;
            if (accept("AS")) {
                Token reference = variableName();
                alias = environmentAliases.get(reference.text());
                if (alias == null) {
                    throw error(reference.position(), "AS requires a declared Environment reference: " + reference.text());
                }
            }
            expect(Kind.SEMICOLON, "';'");
            return new EnvironmentCreate(position, target, alias);
        }

        private Statement assignment() {
            Position position = expect("SET").position();
            if (rowHead()) {
                String row = rowTarget();
                expect(Kind.EQUAL, "'='");
                var lookup = lookup(LookupKind.ROW);
                expect(Kind.SEMICOLON, "';'");
                rowValues.add(row);
                return new EsqlMapping.AssignRow(position, row, lookup);
            }
            String symbol = localStringSymbol();
            if (symbol != null) {
                consume();
                expect(Kind.EQUAL, "'='");
                Value value = nullableValue();
                expect(Kind.SEMICOLON, "';'");
                return new AssignString(position, symbol, value);
            }
            if (environmentHead()) {
                EnvironmentPath path = environmentPath(false);
                expect(Kind.EQUAL, "'='");
                Value value = nullableValue();
                expect(Kind.SEMICOLON, "';'");
                return new EnvironmentAssign(position, path, value);
            }
            Position targetPosition = current.position();
            Path target = path();
            if (target.root() != Root.OUTPUT) {
                throw error(targetPosition, "SET target must be an OutputRoot.XMLNSC path");
            }
            boolean valueOnly = accept("VALUE");
            expect(Kind.EQUAL, "'='");
            Value value = valueOnly ? value() : nullableValue();
            expect(Kind.SEMICOLON, "';'");
            return new Assign(position, target, value, valueOnly);
        }

        private Branch branch(int depth) {
            var result = branchTail(expect("IF").position(), depth);
            expect("END");
            expect("IF");
            expect(Kind.SEMICOLON, "';'");
            return result;
        }

        private Branch branchTail(Position position, int depth) {
            if (depth >= MAX_BRANCH_DEPTH) {
                throw error(position, "maximum IF nesting depth exceeded");
            }
            var condition = condition();
            expect("THEN");
            var yes = branchBody(depth + 1);
            List<Statement> no = List.of();
            if (current.is("ELSEIF")) {
                no = List.of(branchTail(consume().position(), depth + 1));
            } else if (accept("ELSE")) {
                no = branchBody(depth + 1);
            }
            return new Branch(position, condition, yes, no);
        }

        private Operation condition() {
            enterExpression();
            try {
                Operation result = conjunction();
                while (accept("OR")) {
                    result = new Operation(Op.OR, result, conjunction());
                }
                return result;
            } finally {
                expressionDepth--;
            }
        }

        private Operation conjunction() {
            Operation result = predicate();
            while (accept("AND")) {
                result = new Operation(Op.AND, result, predicate());
            }
            return result;
        }

        private Operation predicate() {
            if (current.kind() == Kind.LPAREN) {
                consume();
                var nested = condition();
                expect(Kind.RPAREN, "')'");
                return nested;
            }
            if (payloadMode && current.is("EXISTS")) {
                return new Operation(Op.EXISTS, lookup(LookupKind.EXISTS));
            }
            Value left = value();
            if (accept("IS")) {
                boolean not = accept("NOT");
                expect("NULL");
                return new Operation(not ? Op.IS_NOT_NULL : Op.IS_NULL, left);
            }
            expect(Kind.EQUAL, "'='");
            return new Operation(Op.EQUAL, left, value());
        }

        private List<Statement> branchBody(int depth) {
            var outerReferences = environmentAliases;
            var outerVariables = stringVariables;
            environmentAliases = new HashMap<>(outerReferences);
            stringVariables = new HashMap<>(outerVariables);
            try {
                return statements(depth, false, false);
            } finally {
                environmentAliases = outerReferences;
                stringVariables = outerVariables;
            }
        }

        private Value nullableValue() {
            return accept("NULL") ? new NullValue() : value();
        }

        private void enterExpression() {
            if (++expressionDepth > MAX_BRANCH_DEPTH) {
                throw error(current.position(), "maximum expression nesting depth exceeded");
            }
        }

        private Value value() {
            enterExpression();
            try {
                Value result = operand();
                while (current.kind() == Kind.CONCAT) {
                    consume();
                    result = new Operation(Op.CONCAT, result, operand());
                }
                return result;
            } finally {
                expressionDepth--;
            }
        }

        private Value operand() {
            if (current.kind() == Kind.STRING) {
                return new Text(consume().text());
            }
            if (current.kind() == Kind.NUMBER) {
                return integer();
            }
            if (aliases.containsKey(current.text()) || localStringSymbol() != null || rowHead()) {
                return scalarRead();
            }
            if (accept("COALESCE")) {
                expect(Kind.LPAREN, "'('");
                var arguments = new ArrayList<Value>();
                arguments.add(nullableValue());
                do {
                    expect(Kind.COMMA, "','");
                    arguments.add(nullableValue());
                } while (current.kind() == Kind.COMMA);
                expect(Kind.RPAREN, "')'");
                return new Coalesce(arguments);
            }
            if (current.is("TRIM") || current.is("LENGTH") || current.is("SUBSTRING")) {
                var function = consume();
                expect(Kind.LPAREN, "'('");
                var text = nullableValue();
                Operation result;
                if (function.is("SUBSTRING")) {
                    expect("FROM");
                    var start = integer();
                    expect("FOR");
                    result = new Operation(Op.SUBSTRING, text, start, integer());
                } else {
                    result = new Operation(function.is("TRIM") ? Op.TRIM : Op.LENGTH, text);
                }
                expect(Kind.RPAREN, "')'");
                return result;
            }
            if (accept("CASE")) {
                var choices = new ArrayList<Value>();
                Value selector = current.is("WHEN") ? null : value();
                do {
                    expect("WHEN");
                    choices.add(selector == null ? condition() : new Operation(Op.EQUAL, selector, value()));
                    expect("THEN");
                    choices.add(nullableValue());
                } while (current.is("WHEN"));
                Value result = accept("ELSE") ? nullableValue() : new NullValue();
                expect("END");
                for (int i = choices.size() - 2; i >= 0; i -= 2) {
                    result = new Operation(Op.CHOICE, choices.get(i), choices.get(i + 1), result);
                }
                return result;
            }
            if (payloadMode && current.is("THE")) {
                return lookup(LookupKind.SCALAR);
            }
            return scalarRead();
        }

        private Text integer() {
            var number = expect(Kind.NUMBER, "a non-negative integer literal");
            try {
                return new Text(Integer.toString(Integer.parseInt(number.text())));
            } catch (NumberFormatException e) {
                throw error(number.position(), "integer literal out of range");
            }
        }

        private boolean rowHead() {
            return current.kind() == Kind.WORD && rows.contains(current.text());
        }

        private String rowTarget() {
            String name = consume().text();
            while (current.kind() == Kind.DOT) {
                consume();
                name += "." + fieldName().text();
            }
            return name;
        }

        private Statement rowProcedure() {
            var position = expect("CALL").position();
            var name = new ArrayList<String>();
            name.add(fieldName().text());
            while (current.kind() == Kind.DOT) {
                consume();
                name.add(fieldName().text());
            }
            expect(Kind.LPAREN, "'('");
            var keys = new ArrayList<LookupKey>();
            while (true) {
                if (rowHead()) {
                    String target = rowTarget();
                    if (current.kind() == Kind.RPAREN && !keys.isEmpty()) {
                        consume();
                        expect(Kind.SEMICOLON, "';'");
                        rowValues.add(target);
                        return new EsqlMapping.AssignRow(position, target,
                            new Lookup(position, name, "*", keys, LookupKind.PROCEDURE));
                    }
                    keys.add(new LookupKey("arg" + (keys.size() + 1), rowRead(target, position)));
                } else {
                    keys.add(new LookupKey("arg" + (keys.size() + 1), value()));
                }
                expect(Kind.COMMA, "',' before a ROW result");
            }
        }

        private Value rowRead(String path, Position position) {
            int dot = path.lastIndexOf('.');
            if (dot <= 0 || !rowValues.contains(path.substring(0, dot))) {
                throw error(position, "ROW field requires a previous row lookup: " + path);
            }
            return new EsqlMapping.RowRead(path.substring(0, dot), path.substring(dot + 1));
        }

        private Lookup lookup(LookupKind kind) {
            Position position = expect(kind == LookupKind.EXISTS ? "EXISTS" : "THE").position();
            expect(Kind.LPAREN, "'('");
            expect("SELECT");
            Token resultAlias = null;
            String column = "*";
            if (kind == LookupKind.EXISTS) {
                if (!integer().value().equals("1")) {
                    throw error(position, "expected EXISTS(SELECT 1 ...)");
                }
            } else {
                if (kind == LookupKind.SCALAR) {
                    expect("ITEM");
                }
                resultAlias = fieldName();
                expect(Kind.DOT, "'.'");
                column = kind == LookupKind.ROW ? expect(Kind.STAR, "'*'").text() : fieldName().text();
            }
            expect("FROM");
            expect("Database");
            var table = new ArrayList<String>();
            do {
                expect(Kind.DOT, "'.' and a fixed database table name");
                table.add(fieldName().text());
            } while (current.kind() == Kind.DOT && table.size() < 3);
            expect("AS");
            String alias = fieldName().text();
            if (resultAlias != null && !alias.equals(resultAlias.text())) {
                throw error(resultAlias.position(), "SELECT must read the selected table alias");
            }
            expect("WHERE");
            var keys = new ArrayList<LookupKey>();
            do {
                keys.add(lookupKey(alias));
            } while (accept("AND"));
            expect(Kind.RPAREN, "')' after the lookup predicates");
            return new Lookup(position, table, column, keys, kind);
        }

        private LookupKey lookupKey(String alias) {
            if (current.text().equals(alias)) {
                var name = column(alias);
                expect(Kind.EQUAL, "'='");
                return new LookupKey(name, value());
            }
            if (accept("CONTAINS")) {
                expect(Kind.LPAREN, "'('");
                delimiter();
                expect(Kind.CONCAT, "'||'");
                var name = column(alias);
                expect(Kind.CONCAT, "'||'");
                delimiter();
                expect(Kind.COMMA, "','");
                delimiter();
                expect(Kind.CONCAT, "'||'");
                var key = operand();
                expect(Kind.CONCAT, "'||'");
                delimiter();
                expect(Kind.RPAREN, "')'");
                return new LookupKey(name, key, LookupPredicate.COMMA_DELIMITED_CONTAINS);
            }
            var key = value();
            expect(Kind.EQUAL, "'='");
            return new LookupKey(column(alias), key);
        }

        private void delimiter() {
            var token = expect(Kind.STRING, "a comma delimiter");
            if (!token.text().equals(",")) {
                throw error(token.position(), "expected a comma delimiter in CONTAINS");
            }
        }

        private String column(String alias) {
            var predicate = fieldName();
            if (!alias.equals(predicate.text())) {
                throw error(predicate.position(), "Lookup predicate must use the selected table alias");
            }
            expect(Kind.DOT, "'.'");
            return fieldName().text();
        }

        private boolean environmentHead() {
            return payloadMode && current.kind() == Kind.WORD
                    && (current.is("Environment") || environmentAliases.containsKey(current.text()));
        }

        private EnvironmentPath environmentPath(boolean allowRoot) {
            if (!environmentHead()) {
                throw error(current.position(), "expected Environment or a declared Environment reference");
            }
            Token head = consume();
            String slot = environmentAliases.get(head.text());
            var segments = new ArrayList<String>();
            while (current.kind() == Kind.DOT) {
                consume();
                Token name = fieldName();
                if (name.text().contains(".") || !XML_LOCAL_NAME.matcher(name.text()).matches()) {
                    throw error(name.position(), "unsupported Environment field name '" + name.text() + "'");
                }
                segments.add(name.text());
            }
            if (!allowRoot && slot == null && segments.isEmpty()) {
                throw error(head.position(), "expected an Environment field, not the root");
            }
            return new EnvironmentPath(slot, segments);
        }

        private String localStringSymbol() {
            return payloadMode && current.kind() == Kind.WORD ? stringVariables.get(current.text()) : null;
        }

        private Value scalarRead() {
            if (rowHead()) {
                var position = current.position();
                return rowRead(rowTarget(), position);
            }
            String symbol = localStringSymbol();
            if (symbol != null) {
                consume();
                return new Variable(symbol);
            }
            if (environmentHead()) {
                return new EnvironmentRead(environmentPath(false));
            }
            Position position = current.position();
            Path path = path();
            if (path.root() != Root.INPUT && !payloadMode) {
                throw error(position, "only InputRoot.XMLNSC paths may be read");
            }
            return new Read(path);
        }

        private Path path() {
            Token head = expect(Kind.WORD, "InputRoot, OutputRoot, or a declared input reference");
            Root root;
            List<Segment> segments = new ArrayList<>();
            if (head.is("InputRoot") || head.is("OutputRoot")) {
                root = head.is("InputRoot") ? Root.INPUT : Root.OUTPUT;
                expect(Kind.DOT, "'.'");
                if (current.kind() != Kind.WORD || !current.text().equals("XMLNSC")) {
                    throw error(current.position(), "only the XMLNSC tree is supported");
                }
                consume();
                expect(Kind.DOT, "'.' and an XML element");
                segments.add(segment());
            } else {
                Path alias = aliases.get(head.text());
                if (alias == null) {
                    throw error(head.position(), "unknown input reference '" + head.text() + "'");
                }
                root = alias.root();
                segments.addAll(alias.segments());
            }
            while (current.kind() == Kind.DOT) {
                consume();
                segments.add(segment());
            }
            return new Path(root, List.copyOf(segments));
        }

        private Segment segment() {
            Token name = fieldName();
            String namespace = "";
            if (current.kind() == Kind.COLON) {
                namespace = namespaces.get(name.text());
                if (namespace == null) {
                    throw error(name.position(), "unknown namespace prefix '" + name.text() + "'");
                }
                consume();
                name = fieldName();
            }
            if (!XML_LOCAL_NAME.matcher(name.text()).matches()) {
                throw error(name.position(), "invalid or unsupported XML local name '" + name.text() + "'");
            }
            return new Segment(namespace, name.text());
        }

        private Token fieldName() {
            if (current.kind() == Kind.WORD || current.kind() == Kind.QUOTED_NAME) {
                return consume();
            }
            throw error(current.position(), "expected an XML element name, found " + describe(current));
        }

        private Token variableName() {
            Token name = expect(Kind.WORD, "a name");
            if (SYNTAX_WORDS.stream().anyMatch(name::is)) {
                throw error(name.position(), "expected a name, found keyword " + name.text());
            }
            return name;
        }

        private boolean accept(String word) {
            if (!current.is(word)) {
                return false;
            }
            consume();
            return true;
        }

        private Token expect(String word) {
            if (!current.is(word)) {
                throw error(current.position(), "expected " + word + ", found " + describe(current));
            }
            return consume();
        }

        private Token expect(Kind kind, String expected) {
            if (current.kind() != kind) {
                throw error(current.position(), "expected " + expected + ", found " + describe(current));
            }
            return consume();
        }

        private Token consume() {
            Token previous = current;
            current = lexer.next();
            return previous;
        }

        private static String describe(Token token) {
            return switch (token.kind()) {
                case EOF -> "end of source";
                case STRING -> "a string literal";
                default -> "'" + token.text() + "'";
            };
        }
    }

    private static final class Lexer {

        private final String source;
        private int index;
        private int line = 1;
        private int column = 1;

        private final EsqlRoutineExpansion.Expanded expanded;

        Lexer(String source, EsqlRoutineExpansion.Expanded expanded) {
            this.source = source;
            this.expanded = expanded;
            if (startsWith("\uFEFF")) {
                index++;
            }
        }

        Token next() {
            skipTrivia();
            Position position = position();
            if (atEnd()) {
                return new Token(Kind.EOF, "", position);
            }
            char character = advance();
            return switch (character) {
                case '*' -> new Token(Kind.STAR, "*", position);
                case '|' -> {
                    if (!startsWith("|")) {
                        throw error(position, "expected concatenation operator");
                    }
                    advance();
                    yield new Token(Kind.CONCAT, "||", position);
                }
                case '.' -> new Token(Kind.DOT, ".", position);
                case ':' -> new Token(Kind.COLON, ":", position);
                case '=' -> new Token(Kind.EQUAL, "=", position);
                case '(' -> new Token(Kind.LPAREN, "(", position);
                case ')' -> new Token(Kind.RPAREN, ")", position);
                case ',' -> new Token(Kind.COMMA, ",", position);
                case ';' -> new Token(Kind.SEMICOLON, ";", position);
                case '\'' -> delimited(Kind.STRING, character, position);
                case '"' -> delimited(Kind.QUOTED_NAME, character, position);
                default -> {
                    if (character >= '0' && character <= '9') {
                        int start = index - 1;
                        while (!atEnd() && Character.isDigit(source.charAt(index))) {
                            advance();
                        }
                        yield new Token(Kind.NUMBER, source.substring(start, index), position);
                    }
                    if (!wordStart(character)) {
                        throw error(position, "unsupported character '" + character + "'");
                    }
                    int start = index - 1;
                    while (!atEnd() && wordPart(source.charAt(index))) {
                        advance();
                    }
                    yield new Token(Kind.WORD, source.substring(start, index), position);
                }
            };
        }

        private Token delimited(Kind kind, char delimiter, Position position) {
            StringBuilder value = new StringBuilder();
            while (!atEnd()) {
                char character = source.charAt(index);
                if (character != delimiter) {
                    int start = index;
                    advance();
                    value.append(source, start, index);
                } else {
                    advance();
                    if (atEnd() || source.charAt(index) != delimiter) {
                        return new Token(kind, value.toString(), position);
                    }
                    advance();
                    value.append(delimiter);
                }
            }
            throw error(position, kind == Kind.STRING ? "unterminated string literal" : "unterminated quoted name");
        }

        private void skipTrivia() {
            while (!atEnd()) {
                if (Character.isWhitespace(source.charAt(index))) {
                    advance();
                } else if (startsWith("--")) {
                    while (!atEnd() && source.charAt(index) != '\r' && source.charAt(index) != '\n') {
                        advance();
                    }
                } else if (startsWith("/*!{")) {
                    throw error(position(), "executable comments are outside the supported ESQL profile");
                } else if (startsWith("/*")) {
                    skipBlockComment();
                } else {
                    return;
                }
            }
        }

        private void skipBlockComment() {
            Position start = position();
            advance();
            advance();
            while (!atEnd() && !startsWith("*/")) {
                advance();
            }
            if (atEnd()) {
                throw error(start, "unterminated block comment");
            }
            advance();
            advance();
        }

        private Position position() {
            return expanded.position(index, line, column);
        }

        private boolean startsWith(String text) {
            return source.startsWith(text, index);
        }

        private boolean atEnd() {
            return index == source.length();
        }

        private char advance() {
            char character = source.charAt(index++);
            if (character == '\r' || character == '\n') {
                if (character == '\r' && !atEnd() && source.charAt(index) == '\n') {
                    index++;
                }
                line++;
                column = 1;
            } else {
                column++;
            }
            return character;
        }

        private static boolean wordStart(char character) {
            return character >= 'A' && character <= 'Z'
                    || character >= 'a' && character <= 'z'
                    || character == '_';
        }

        private static boolean wordPart(char character) {
            return wordStart(character) || character >= '0' && character <= '9';
        }
    }
}
