package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.AssignString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.DeclareString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentAssign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentBind;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentCreate;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentRead;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Lookup;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.LookupKey;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.NullValue;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Variable;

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
        return new Parser(Objects.requireNonNull(source, "source"), payloadMode).parse();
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
        WORD, QUOTED_NAME, STRING, DOT, COLON, EQUAL, LPAREN, RPAREN, COMMA, SEMICOLON, EOF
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
        private int nextSlot;
        private int nextString;
        private Token current;

        Parser(String source, boolean payloadMode) {
            lexer = new Lexer(source);
            this.payloadMode = payloadMode;
            current = lexer.next();
        }

        Program parse() {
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
            List<Statement> statements = statements(0, true);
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
            if (namespaces.containsKey(name.text()) || aliases.containsKey(name.text())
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
            } else if (statements != null && acceptStringType()) {
                declareString(name, position, statements);
            } else if (statements != null && accept("REFERENCE")) {
                expect("TO");
                if (environmentHead()) {
                    bind(name, position, statements);
                    return;
                }
                Position reference = current.position();
                Path path = path();
                if (path.root() != Root.INPUT && !payloadMode) {
                    throw error(reference, "only input XMLNSC paths may be aliased");
                }
                expect(Kind.SEMICOLON, "';'");
                aliases.put(name.text(), path);
            } else {
                throw error(current.position(), statements == null
                        ? "only NAMESPACE declarations are supported outside Main"
                        : payloadMode ? "only NAMESPACE, REFERENCE and CHARACTER declarations are supported here"
                        : "only NAMESPACE and REFERENCE declarations are supported here");
            }
        }

        private List<Statement> statements(int depth, boolean topLevel) {
            List<Statement> result = new ArrayList<>();
            while (!current.is("END") && !(topLevel ? current.is("RETURN") : current.is("ELSE"))) {
                if (current.is("SET")) {
                    result.add(assignment());
                } else if (current.is("IF")) {
                    result.add(branch(depth));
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
            expect(Kind.EQUAL, "'='");
            Value value = value();
            expect(Kind.SEMICOLON, "';'");
            return new Assign(position, target, value);
        }

        private Branch branch(int depth) {
            Position position = expect("IF").position();
            if (depth >= MAX_BRANCH_DEPTH) {
                throw error(position, "maximum IF nesting depth exceeded");
            }
            Value left = value();
            expect(Kind.EQUAL, "'='");
            Value right = value();
            expect("THEN");
            List<Statement> whenTrue = branchBody(depth + 1);
            List<Statement> whenFalse = accept("ELSE") ? branchBody(depth + 1) : List.of();
            expect("END");
            expect("IF");
            expect(Kind.SEMICOLON, "';'");
            return new Branch(position, left, right, whenTrue, whenFalse);
        }

        private List<Statement> branchBody(int depth) {
            var outerReferences = environmentAliases;
            var outerVariables = stringVariables;
            environmentAliases = new HashMap<>(outerReferences);
            stringVariables = new HashMap<>(outerVariables);
            try {
                return statements(depth, false);
            } finally {
                environmentAliases = outerReferences;
                stringVariables = outerVariables;
            }
        }

        private Value nullableValue() {
            return accept("NULL") ? new NullValue() : value();
        }

        private Value value() {
            if (current.kind() == Kind.STRING) {
                return new Text(consume().text());
            }
            if (payloadMode && current.is("COALESCE")) {
                consume();
                expect(Kind.LPAREN, "'('");
                Value primary = payloadRead();
                expect(Kind.COMMA, "','");
                Text fallback = new Text(expect(Kind.STRING, "a string literal fallback").text());
                expect(Kind.RPAREN, "')'");
                return new Coalesce(primary, fallback);
            }
            return payloadRead();
        }

        private Value payloadRead() {
            if (payloadMode && current.is("THE")) {
                return lookup();
            }
            return scalarRead();
        }

        private Lookup lookup() {
            Position position = expect("THE").position();
            expect(Kind.LPAREN, "'('");
            expect("SELECT");
            expect("ITEM");
            var resultAlias = fieldName();
            expect(Kind.DOT, "'.'");
            String column = fieldName().text();
            expect("FROM");
            expect("Database");
            var table = new ArrayList<String>();
            do {
                expect(Kind.DOT, "'.' and a fixed database table name");
                table.add(fieldName().text());
            } while (current.kind() == Kind.DOT && table.size() < 3);
            expect("AS");
            String alias = fieldName().text();
            if (!alias.equals(resultAlias.text())) {
                throw error(resultAlias.position(), "SELECT ITEM must read a column of the selected table alias");
            }
            expect("WHERE");
            var keys = new ArrayList<LookupKey>();
            do {
                Token predicateAlias = fieldName();
                if (!alias.equals(predicateAlias.text())) {
                    throw error(predicateAlias.position(), "Lookup predicate must use the selected table alias");
                }
                expect(Kind.DOT, "'.'");
                String keyColumn = fieldName().text();
                expect(Kind.EQUAL, "'='");
                Value key = current.kind() == Kind.STRING ? new Text(consume().text()) : scalarRead();
                keys.add(new LookupKey(keyColumn, key));
            } while (accept("AND"));
            expect(Kind.RPAREN, "')' after the lookup predicates");
            return new Lookup(position, table, column, keys);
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

        Lexer(String source) {
            this.source = source;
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
            return new Position(line, column);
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
