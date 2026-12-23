package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopModel.*;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;

import java.util.*;
import java.util.regex.Pattern;

public final class EsqlLoopParser {

    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_]*");
    private static final Pattern XML_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final int MAX_DEPTH = 128;
    private static final Set<String> RESERVED = Set.of(
            "INPUTROOT", "OUTPUTROOT", "ENVIRONMENT", "LOCALENVIRONMENT", "DATABASE",
            "DECLARE", "REFERENCE", "NAMESPACE", "TO", "INTEGER", "CHARACTER", "CHAR", "BEGIN", "END", "CREATE",
            "SET", "RETURN", "FOR", "AS", "DO", "REPEAT", "UNTIL", "IF", "THEN", "ELSE",
            "ELSEIF", "TRUE", "FALSE", "NULL", "CARDINALITY", "COALESCE");

    private enum Kind {
        INPUT, OUTPUT, INTEGER, CHARACTER, NAMESPACE, ENVIRONMENT, ROW
    }

    private record Local(Kind kind, String symbol, EsqlMapping.Path inherited) {
        Local(Kind kind, String symbol) {
            this(kind, symbol, null);
        }
    }

    private final List<Token> tokens;
    private final Deque<Map<String, Local>> scopes = new ArrayDeque<>();
    private Set<String> rowValues = Set.of();
    private int index;
    private int sequence;

    private EsqlLoopParser(String source, EsqlRoutineExpansion.Expanded expanded) {
        tokens = expanded.scan(source);
    }

    public static Program parse(String source) {
        return parse(Objects.requireNonNull(source, "source"), new EsqlRoutineExpansion.Expanded(source));
    }

    static Program parse(String source, EsqlRoutineExpansion.Expanded expanded) {
        var parser = new EsqlLoopParser(source, expanded);
        if (parser.hasDatabaseAccess()) {
            return parser.afterLookups(EsqlMapStructParser.beforeLoop(source, expanded));
        }
        return parser.program();
    }

    private boolean hasDatabaseAccess() {
        for (int i = 0; i + 2 < tokens.size(); i++) {
            var word = tokens.get(i).text();
            if (word.equalsIgnoreCase("FROM") && tokens.get(i + 1).text().equalsIgnoreCase("Database")
                    && tokens.get(i + 2).text().equals(".")) {
                return true;
            }
            if (word.equalsIgnoreCase("DECLARE") && tokens.get(i + 2).text().equalsIgnoreCase("ROW")) {
                return true;
            }
        }
        return false;
    }

    private Program afterLookups(EsqlMapStructParser.Prefix prefix) {
        while (current().start() < prefix.loopOffset()) {
            index++;
        }
        var outer = new HashMap<String, Local>();
        prefix.namespaces().forEach((name, uri) -> outer.put(name, new Local(Kind.NAMESPACE, uri)));
        prefix.strings().forEach((name, symbol) -> outer.put(name, new Local(Kind.CHARACTER, symbol)));
        prefix.environmentAliases().forEach((name, symbol) -> outer.put(name, new Local(Kind.ENVIRONMENT, symbol)));
        sequence = prefix.nextSlot();
        prefix.rows().forEach(name -> outer.put(name, new Local(Kind.ROW, name)));
        rowValues = prefix.rowValues();
        prefix.aliases().forEach((name, path) -> outer.put(name, new Local(
                path.root() == EsqlMapping.Root.INPUT ? Kind.INPUT : Kind.OUTPUT, name, path)));
        scopes.push(outer);
        return body(prefix.program().moduleName(), prefix.program());
    }

    private Program program() {
        scopes.push(new HashMap<>());
        namespaces();
        expect("CREATE", "COMPUTE", "MODULE");
        String module = identifier().text();
        namespaces();
        expect("CREATE", "FUNCTION", "Main", "(", ")", "RETURNS", "BOOLEAN", "BEGIN");
        return body(module, null);
    }

    private Program body(String module, EsqlMapping.Program prefix) {
        var statements = block(0);
        if (accept("RETURN")) {
            if (!accept("FALSE")) {
                expect("TRUE");
            }
            expect(";");
        }
        expect("END", ";", "END", "MODULE", ";");
        if (!at("")) {
            throw current().error("expected end of module");
        }
        return new Program(module, statements, prefix);
    }

    private void namespaces() {
        while (accept("DECLARE")) {
            var name = identifier();
            expect("NAMESPACE");
            declare(name, new Local(Kind.NAMESPACE, literal()));
            expect(";");
        }
    }

    private List<Statement> block(int depth) {
        checkDepth(depth);
        var statements = new ArrayList<Statement>();
        while (!at("END") && !at("UNTIL") && !at("ELSE") && !at("ELSEIF") && !(depth == 0 && at("RETURN"))) {
            var start = current();
            var position = position(start);
            if (accept("DECLARE")) {
                declaration(position, statements);
            } else if (accept("SET")) {
                statements.add(assignment(position));
            } else if (accept("CREATE")) {
                statements.add(accept("FIELD") ? createEnvironment(position) : append(position));
            } else if (accept("FOR")) {
                var name = identifier();
                expect("AS");
                var collection = reference(true, 0);
                expect("DO");
                scopes.push(new HashMap<>());
                var item = new Local(Kind.INPUT, "item" + sequence++);
                declare(name, item);
                statements.add(new ForEach(position, item.symbol(), collection, block(depth + 1)));
                scopes.pop();
                expect("END", "FOR");
            } else if (accept("REPEAT")) {
                var body = nested(depth + 1);
                expect("UNTIL");
                statements.add(new Repeat(position, body, condition()));
                expect("END", "REPEAT");
            } else if (accept("IF")) {
                statements.add(branch(position, depth + 1));
                expect("END", "IF");
            } else {
                throw start.error("unsupported statement in iterative payload: " + start.text());
            }
            expect(";");
        }
        return statements;
    }

    private List<Statement> nested(int depth) {
        scopes.push(new HashMap<>());
        var statements = block(depth);
        scopes.pop();
        return statements;
    }

    private Branch branch(Position position, int depth) {
        checkDepth(depth);
        var condition = condition();
        expect("THEN");
        var yes = nested(depth);
        List<Statement> no = List.of();
        var next = current();
        if (accept("ELSEIF")) {
            no = List.of(branch(position(next), depth + 1));
        } else if (accept("ELSE")) {
            no = nested(depth);
        }
        return new Branch(position, condition, yes, no);
    }

    private void declaration(Position position, List<Statement> statements) {
        var name = identifier();
        if (accept("NAMESPACE")) {
            declare(name, new Local(Kind.NAMESPACE, literal()));
        } else if (accept("INTEGER")) {
            var initial = at(";") ? new NullValue() : value(0);
            String symbol = "int" + sequence++;
            declare(name, new Local(Kind.INTEGER, symbol));
            statements.add(new DeclareInt(position, symbol, initial));
        } else if (accept("CHARACTER") || accept("CHAR")) {
            var initial = at(";") ? new NullValue() : value(0);
            if (lookup(name.text()) != null) {
                throw name.error("duplicate or shadowing CHARACTER declaration " + name.text());
            }
            String symbol = "text" + sequence++;
            declare(name, new Local(Kind.CHARACTER, symbol));
            statements.add(new DeclareCharacter(position, symbol, initial));
        } else {
            expect("REFERENCE", "TO");
            if (environmentReference()) {
                var path = environmentPath(true);
                String symbol = "e" + sequence++;
                declare(name, new Local(Kind.ENVIRONMENT, symbol));
                statements.add(new EnvironmentBind(position, symbol, path));
                return;
            }
            var origin = origin(current());
            var target = reference(false, 0);
            String symbol = "ref" + sequence++;
            declare(name, new Local(origin, symbol));
            statements.add(new Bind(position, symbol, target));
        }
    }

    private Statement assignment(Position position) {
        if (environmentReference()) {
            var target = environmentPath(false);
            expect("=");
            return new EnvironmentAssign(position, target, value(0));
        }
        var local = lookup(current().text());
        if (local != null && local.kind() == Kind.INTEGER) {
            index++;
            expect("=");
            return new AssignInt(position, local.symbol(), value(0));
        }
        if (local != null && local.kind() == Kind.CHARACTER) {
            index++;
            expect("=");
            return new AssignCharacter(position, local.symbol(), value(0));
        }
        var target = output();
        boolean valueOnly = accept("VALUE");
        expect("=");
        var start = current();
        var expression = value(0);
        if (valueOnly && expression instanceof NullValue) {
            throw start.error("SET VALUE = NULL does not remove the XML element");
        }
        return new Assign(position, target, expression, valueOnly);
    }

    private boolean environmentReference() {
        var local = lookup(current().text());
        return at("Environment") || local != null && local.kind() == Kind.ENVIRONMENT;
    }

    private EnvironmentPath environmentPath(boolean allowRoot) {
        if (!environmentReference()) {
            throw current().error("expected an Environment path");
        }
        var local = lookup(current().text());
        index++;
        var fields = new ArrayList<String>();
        while (accept(".")) {
            var field = current();
            var name = fieldName();
            if (!ENVIRONMENT_NAME.matcher(name).matches()) {
                throw field.error("expected a static Environment field name without dots");
            }
            fields.add(name);
        }
        if (at("[") || at(":")) {
            throw current().error("Environment fields do not support indexing or namespaces");
        }
        if (local == null && !allowRoot && fields.isEmpty()) {
            throw current().error("expected an Environment field");
        }
        return new EnvironmentPath(local == null ? null : local.symbol(), fields);
    }

    private EnvironmentCreate createEnvironment(Position position) {
        var path = environmentPath(false);
        String alias = null;
        if (accept("AS")) {
            var name = identifier();
            var local = lookup(name.text());
            if (local == null || local.kind() != Kind.ENVIRONMENT) {
                throw name.error("AS requires a declared Environment reference");
            }
            alias = local.symbol();
        }
        return new EnvironmentCreate(position, path, alias);
    }

    private Append append(Position position) {
        expect("LASTCHILD", "OF");
        var parent = output();
        String uri = "";
        if (accept("NAMESPACE")) {
            uri = atLiteral() ? literal() : namespace(identifier());
        }
        expect("NAME");
        var name = current();
        return new Append(position, parent, segment(name, uri, literal()), null);
    }

    private Condition condition() {
        var start = current();
        boolean wrapped = accept("(");
        var left = value(0);
        String operator;
        if (accept("=")) {
            operator = "=";
        } else if (accept("<")) {
            operator = accept(">") ? "<>" : accept("=") ? "<=" : "<";
        } else if (accept(">")) {
            operator = accept("=") ? ">=" : ">";
        } else if (accept("!")) {
            expect("=");
            operator = "<>";
        } else {
            throw current().error("expected comparison operator");
        }
        var right = value(0);
        if (wrapped) {
            expect(")");
        }
        return new Condition(position(start), left, operator, right);
    }

    private Value value(int depth) {
        checkDepth(depth);
        var left = atom(depth);
        int operations = 0;
        while (at("+") || at("-")) {
            checkDepth(depth + ++operations);
            String operator = tokens.get(index++).text();
            left = new Arithmetic(left, operator, atom(depth));
        }
        return left;
    }

    private Value atom(int depth) {
        var start = current();
        if ((at("THE") || at("EXISTS")) && tokens.get(index + 1).text().equals("(")) {
            throw start.error("Database lookups inside or after a loop require manual mapping");
        }
        if (environmentReference()) {
            return new EnvironmentRead(environmentPath(false));
        }
        if (accept("COALESCE")) {
            expect("(");
            var arguments = new ArrayList<Value>();
            arguments.add(value(depth + 1));
            do {
                expect(",");
                arguments.add(value(depth + 1));
            } while (at(","));
            expect(")");
            return new Coalesce(arguments);
        }
        if (at("TRIM") && lookup(start.text()) == null) {
            expect("TRIM", "(");
            var source = value(depth + 1);
            expect(")");
            return new Trim(source);
        }
        if (at("SUBSTRING") && lookup(start.text()) == null) {
            expect("SUBSTRING", "(");
            var source = value(depth + 1);
            expect("FROM");
            int offset = substringNumber(depth, false);
            expect("FOR");
            int length = substringNumber(depth, true);
            expect(")");
            return new Substring(source, offset, length);
        }
        if (accept("CARDINALITY")) {
            expect("(");
            var collection = reference(true, depth);
            expect(")");
            return new Cardinality(collection);
        }
        if (atLiteral()) {
            return new Text(literal());
        }
        if (accept("NULL")) {
            return new NullValue();
        }
        if (at("+") || at("-") || DIGITS.matcher(start.text()).matches()) {
            String sign = at("+") || at("-") ? tokens.get(index++).text() : "";
            if (!DIGITS.matcher(current().text()).matches()) {
                throw start.error("expected an integer literal");
            }
            try {
                return new IntegerValue(Long.parseLong(sign + tokens.get(index++).text()));
            } catch (NumberFormatException e) {
                throw start.error("integer literal outside signed 64-bit range");
            }
        }
        var local = lookup(start.text());
        if (local != null && local.kind() == Kind.INTEGER) {
            index++;
            return new Variable(local.symbol());
        }
        if (local != null && local.kind() == Kind.CHARACTER) {
            index++;
            return new CharacterVariable(local.symbol());
        }
        if (local != null && local.kind() == Kind.ROW) {
            index++;
            String row = local.symbol();
            expect(".");
            String column = fieldName();
            while (accept(".")) {
                row += "." + column;
                column = fieldName();
            }
            if (!rowValues.contains(row)) {
                throw start.error("ROW field requires a previous row lookup: " + row);
            }
            return new RowRead(row, column);
        }
        return new Read(reference(false, depth));
    }

    private int substringNumber(int depth, boolean length) {
        var token = current();
        if (!(value(depth + 1) instanceof IntegerValue number)
            || number.value() < (length ? 0 : Integer.MIN_VALUE) || number.value() > Integer.MAX_VALUE) {
            throw token.error(length ? "Expected a nonnegative SUBSTRING length literal"
                : "Expected a SUBSTRING position literal");
        }
        return (int) number.value();
    }

    private Ref output() {
        if (origin(current()) != Kind.OUTPUT) {
            throw current().error("only OutputRoot.XMLNSC paths may be written");
        }
        return reference(false, 0);
    }

    private Kind origin(Token head) {
        if ("InputRoot".equalsIgnoreCase(head.text())) {
            return Kind.INPUT;
        }
        if ("OutputRoot".equalsIgnoreCase(head.text())) {
            return Kind.OUTPUT;
        }
        var local = lookup(head.text());
        if (local == null || local.kind() != Kind.INPUT && local.kind() != Kind.OUTPUT) {
            throw head.error("unknown XML reference " + head.text());
        }
        return local.kind();
    }

    private Ref reference(boolean collection, int depth) {
        var head = current();
        var origin = origin(head);
        var local = lookup(head.text());
        index++;
        Root root = Root.ALIAS;
        var steps = new ArrayList<Step>();
        if (local != null && local.inherited() != null) {
            var path = local.inherited();
            root = path.root() == EsqlMapping.Root.INPUT ? Root.INPUT : Root.OUTPUT;
            path.segments().forEach(segment -> steps.add(new Step(segment, null)));
        } else if (local == null) {
            root = origin == Kind.INPUT ? Root.INPUT : Root.OUTPUT;
            expect(".");
            if (!current().text().equals("XMLNSC")) {
                throw current().error("expected XMLNSC payload");
            }
            index++;
            if (!at(".")) {
                throw current().error("expected an XML root element");
            }
        }
        while (accept(".")) {
            var name = current();
            String field = fieldName();
            String uri = "";
            if (accept(":")) {
                uri = namespace(name);
                name = current();
                field = fieldName();
            }
            var segment = segment(name, uri, field);
            Index selector = null;
            if (accept("[")) {
                if (accept("]")) {
                    if (!collection || at(".")) {
                        throw name.error("[] must terminate a FOR or CARDINALITY collection path");
                    }
                    selector = Selection.ALL;
                } else {
                    selector = accept("<") ? Selection.LAST : new At(value(depth + 1));
                    expect("]");
                }
            }
            steps.add(new Step(segment, selector));
        }
        if (collection && (steps.isEmpty() || steps.getLast().index() != Selection.ALL)) {
            throw head.error("expected a collection path ending in []");
        }
        return new Ref(position(head), root, root == Root.ALIAS ? local.symbol() : null, steps);
    }

    private String namespace(Token prefix) {
        var local = lookup(prefix.text());
        if (local == null || local.kind() != Kind.NAMESPACE) {
            throw prefix.error("unknown namespace prefix " + prefix.text());
        }
        return local.symbol();
    }

    private static Segment segment(Token name, String uri, String field) {
        if (!XML_NAME.matcher(field).matches()) {
            throw name.error("invalid XML element name " + field);
        }
        return new Segment(uri, field);
    }

    private String fieldName() {
        if (current().text().startsWith("\"")) {
            String text = tokens.get(index++).text();
            return text.substring(1, text.length() - 1).replace("\"\"", "\"");
        }
        return identifier().text();
    }

    private boolean atLiteral() {
        return current().text().startsWith("'");
    }

    private String literal() {
        if (!atLiteral()) {
            throw current().error("expected string literal");
        }
        String text = tokens.get(index++).text();
        return text.substring(1, text.length() - 1).replace("''", "'");
    }

    private Token identifier() {
        if (!IDENTIFIER.matcher(current().text()).matches()) {
            throw current().error("expected identifier");
        }
        return tokens.get(index++);
    }

    private void declare(Token name, Local local) {
        if (RESERVED.contains(name.text().toUpperCase(Locale.ROOT))
                || scopes.peek().putIfAbsent(name.text(), local) != null) {
            throw name.error("duplicate or reserved declaration " + name.text());
        }
    }

    private Local lookup(String name) {
        for (var scope : scopes) {
            var local = scope.get(name);
            if (local != null) {
                return local;
            }
        }
        return null;
    }

    private void checkDepth(int depth) {
        if (depth > MAX_DEPTH) {
            throw current().error("maximum iterative payload nesting depth exceeded");
        }
    }

    private static Position position(Token token) {
        return new Position(token.line(), token.column());
    }

    private Token current() {
        return tokens.get(index);
    }

    private boolean at(String expected) {
        return current().text().equalsIgnoreCase(expected);
    }

    private boolean accept(String expected) {
        if (!at(expected)) {
            return false;
        }
        index++;
        return true;
    }

    private void expect(String... expected) {
        for (String item : expected) {
            if (!accept(item)) {
                throw current().error("expected " + item + ", found " + current().text());
            }
        }
    }
}
