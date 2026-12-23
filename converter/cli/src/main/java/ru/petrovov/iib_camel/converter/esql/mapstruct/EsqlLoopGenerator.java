package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopModel.*;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructCompiler.EnvironmentFacts;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.NodeStep;

import javax.xml.namespace.QName;
import java.util.*;

final class EsqlLoopGenerator {

    private static final String STRING = "java.lang.String";
    private static final String ROW_TYPE = "java.util.Map<java.lang.String, java.lang.String>";
    private static final Set<String> SOAP_NAMESPACES = Set.of(
            "http://schemas.xmlsoap.org/soap/envelope/", "http://www.w3.org/2003/05/soap-envelope");

    private enum Type {
        TEXT,
        INTEGER,
        NULL
    }

    private record Expression(String java, Type type) {
    }

    private record Cursor(Model model, boolean output, List<QName> path, String javaType, String java) {

        Cursor withJava(String expression) {
            return new Cursor(model, output, path, javaType, expression);
        }
    }

    private record Collection(Cursor parent, List<QName> path, NodeStep binding) {

        String read() {
            return "items(" + parent.java() + ", " + getter(parent, binding) + ")";
        }

        Cursor item(String java) {
            return new Cursor(parent.model(), parent.output(), path, binding.javaType(), java);
        }
    }

    private record Scope(Map<String, Cursor> references, Map<String, Expression> variables) {

        Scope() {
            this(new LinkedHashMap<>(), new LinkedHashMap<>());
        }

        Scope child() {
            return new Scope(new LinkedHashMap<>(references), new LinkedHashMap<>(variables));
        }

        void requireNew(String name, Position position) {
            if (references.containsKey(name) || variables.containsKey(name)) {
                throw error(position, "Identifier already bound in this scope: " + name);
            }
        }
    }

    private record WriteKey(String owner, String property) {
    }

    private record Parameter(String javaType, String java) {
    }

    private record RowCopy(Parameter source, Cursor target, String from, String to, String calculation, Parameter context) {
    }

    record Continuation(Program program, Model source, Model target, Set<String> environmentKeys,
                        EnvironmentFacts environment) {
        Tail render(String mapperName, Map<String, String> locals, Map<String, String> rows, EsqlStringJava strings) {
            var generator = new EsqlLoopGenerator(source, target, environmentKeys);
            generator.scalarType = mapperName + "ScalarValue";
            generator.environment = environment;
            generator.rows = rows;
            generator.strings = strings;
            var scope = new Scope();
            locals.forEach((symbol, name) -> scope.variables().put(symbol, new Expression(name, Type.TEXT)));
            generator.statements(program.statements(), scope, "        ");
            generator.validate(target, List.of(target.root()), "target", "        ");
            var body = generator.code.toString();
            generator.code.setLength(0);
            generator.code.append(generator.rowMethods);
            generator.writeMethods();
            generator.code.append(HELPERS);
            return new Tail(body, generator.code.toString(), generator.usesEnvironment);
        }
    }

    record Tail(String body, String helpers, boolean usesEnvironment) {
    }

    private final StringBuilder rowMethods = new StringBuilder();
    private final StringBuilder code = new StringBuilder();
    private final Model source;
    private final Model target;
    private final Map<WriteKey, String> writes = new LinkedHashMap<>();
    private final Set<String> environmentKeys;
    private EnvironmentFacts environment = new EnvironmentFacts();
    private boolean usesEnvironment;
    private EsqlStringJava strings = new EsqlStringJava();
    private Map<String, String> rows = Map.of();
    private String scalarType;
    private int sequence;

    private EsqlLoopGenerator(Model source, Model target, Set<String> environmentKeys) {
        this.source = source;
        this.target = target;
        this.environmentKeys = environmentKeys;
    }

    static String generate(Program program, String packageName, String mapperName, Model source, Model target,
                           Set<String> environmentKeys) {
        return new EsqlLoopGenerator(source, target, environmentKeys).render(program, packageName, mapperName);
    }

    private String render(Program program, String packageName, String mapperName) {
        scalarType = mapperName + "ScalarValue";
        statements(program.statements(), new Scope(), "        ");
        String body = code.toString();
        code.setLength(0);
        line("", "package " + packageName + ";");
        line("", "");
        line("", "@org.mapstruct.Mapper");
        line("", "public abstract class " + mapperName + " {");
        line("    ", "public final " + target.javaType() + " map(" + source.javaType() + " input) {");
        if (usesEnvironment) {
            if (mapperName.equals("WorkEnvironment")) {
                throw new IllegalArgumentException("Mapper name conflicts with generated WorkEnvironment class");
            }
            line("        ", "return map(input, java.util.Map.of());");
            line("    ", "}");
            line("", "");
            line("    ", "public final " + target.javaType() + " map(" + source.javaType() + " input, "
                    + "java.util.Map<java.lang.String, java.lang.String> environment) {");
            line("        ", "var workEnvironment = new WorkEnvironment(environment);");
        }
        line("        ", "java.util.Objects.requireNonNull(input, \"input\");");
        line("        ", "var target = new " + target.javaType() + "();");
        code.append(body);
        if (writes.isEmpty() && rowMethods.isEmpty()
            && program.statements().stream().noneMatch(EsqlLoopGenerator::containsAppend)) {
            throw error(new Position(1, 1), "No supported XML payload writes in loop mapping");
        }
        validate(target, List.of(target.root()), "target", "        ");
        line("        ", "return target;");
        line("    ", "}");
        code.append(rowMethods);
        writeMethods();
        if (usesEnvironment) {
            EsqlEnvironmentJava.appendTo(code);
        }
        code.append(strings.usedHelpers());
        code.append(HELPERS);
        line("", "}");
        return code.toString();
    }

    private static boolean containsAppend(Statement statement) {
        return switch (statement) {
            case Append ignored -> true;
            case ForEach loop -> loop.body().stream().anyMatch(EsqlLoopGenerator::containsAppend);
            case Repeat loop -> loop.body().stream().anyMatch(EsqlLoopGenerator::containsAppend);
            case Branch branch -> branch.whenTrue().stream().anyMatch(EsqlLoopGenerator::containsAppend)
                    || branch.whenFalse().stream().anyMatch(EsqlLoopGenerator::containsAppend);
            default -> false;
        };
    }

    private void statements(List<Statement> statements, Scope scope, String indent) {
        for (int i = 0; i < statements.size(); i++) {
            var statement = statements.get(i);
            switch (statement) {
                case ForEach loop -> foreach(loop, scope, indent);
                case Repeat loop -> repeat(loop, scope, indent);
                case Branch branch -> branch(branch, scope, indent);
                case Assign assign -> {
                    var copy = rowCopy(assign, scope);
                    if (copy == null) {
                        assign(assign, scope, indent);
                    } else {
                        i = copyFields(statements, i, copy, scope, indent);
                    }
                }
                case DeclareInt declaration -> declareVariable(declaration.symbol(), declaration.initial(),
                        Type.INTEGER, declaration.position(), scope, indent);
                case DeclareCharacter declaration -> declareVariable(declaration.symbol(), declaration.initial(),
                        Type.TEXT, declaration.position(), scope, indent);
                case AssignInt assign -> assignVariable(assign.symbol(), assign.value(), assign.position(), scope, indent);
                case AssignCharacter assign ->
                        assignVariable(assign.symbol(), assign.value(), assign.position(), scope, indent);
                case Bind bind -> bind(bind, scope, indent);
                case Append append -> append(append, scope, indent);
                case EnvironmentBind bind -> {
                    environment.bind(bind.alias(), bind.path(), bind.position(), environmentKeys);
                    line(indent, "workEnvironment.bind(" + literal(bind.alias()) + ", "
                            + arguments(bind.path()) + ");");
                }
                case EnvironmentCreate create -> {
                    environment.create(create.alias(), create.path(), create.position());
                    line(indent, "workEnvironment.create(" + EsqlEnvironmentJava.stringLiteral(create.alias())
                            + ", " + arguments(create.path()) + ");");
                }
                case EnvironmentAssign assign -> {
                    String value = typed(assign.value(), Type.TEXT, scope, assign.position());
                    if (assign.value() instanceof NullValue) {
                        environment.delete(assign.path(), assign.position());
                    } else {
                        environment.write(assign.path(), assign.position(), definitelyPresent(assign.value(), ignored -> false));
                    }
                    line(indent, "workEnvironment.write(" + value + ", " + arguments(assign.path()) + ");");
                }
            }
        }
    }

    private static boolean definitelyPresent(Value value, java.util.function.Predicate<Ref> requiredInput) {
        return switch (value) {
            case Text ignored -> true;
            case Coalesce coalesce -> coalesce.arguments().stream().anyMatch(item -> definitelyPresent(item, requiredInput));
            case Trim trim -> definitelyPresent(trim.source(), requiredInput);
            case Substring substring -> definitelyPresent(substring.source(), requiredInput);
            case Read read -> requiredInput.test(read.path());
            default -> false;
        };
    }

    private String arguments(EnvironmentPath path) {
        usesEnvironment = true;
        return EsqlEnvironmentJava.arguments(path.alias(), path.segments());
    }

    private void foreach(ForEach loop, Scope scope, String indent) {
        var repeated = collection(loop.collection(), scope);
        if (repeated.parent().output()) {
            throw error(loop.position(), "FOR must enumerate an input XSD collection");
        }
        scope.requireNew(loop.item(), loop.position());
        var item = local("item");
        var inner = scope.child();
        inner.references().put(loop.item(), repeated.item(item));
        line(indent, "for (var " + item + " : " + repeated.read() + ") {");
        var empty = environment.copy();
        statements(loop.body(), inner, indent + "    ");
        environment.merge(empty, loop.position());
        line(indent, "}");
    }

    private void repeat(Repeat loop, Scope scope, String indent) {
        var count = local("iterations");
        line(indent, "int " + count + " = 0;");
        line(indent, "do {");
        line(indent + "    ", "if (++" + count + " > 1_000_000) {");
        line(indent + "        ", "throw new IllegalStateException("
                + literal(location(loop.position()) + " REPEAT did not finish in 1,000,000 iterations") + ");");
        line(indent + "    ", "}");
        statements(loop.body(), scope.child(), indent + "    ");
        line(indent, "} while (!(" + condition(loop.until(), scope) + "));");
    }

    private void branch(Branch branch, Scope scope, String indent) {
        line(indent, "if (" + condition(branch.condition(), scope) + ") {");
        var otherwise = environment.copy();
        statements(branch.whenTrue(), scope.child(), indent + "    ");
        var onMatch = environment;
        environment = otherwise;
        if (!branch.whenFalse().isEmpty()) {
            line(indent, "} else {");
            statements(branch.whenFalse(), scope.child(), indent + "    ");
        }
        environment.merge(onMatch, branch.position());
        line(indent, "}");
    }

    private void declareVariable(String symbol, Value initial, Type type, Position position, Scope scope,
                                 String indent) {
        scope.requireNew(symbol, position);
        var name = local(type == Type.INTEGER ? "counter" : "character");
        var expression = initial == null ? "null" : typed(initial, type, scope, position);
        var javaType = type == Type.INTEGER ? "java.lang.Long" : STRING;
        line(indent, javaType + " " + name + " = " + expression + ";");
        scope.variables().put(symbol, new Expression(name, type));
    }

    private void assignVariable(String symbol, Value value, Position position, Scope scope, String indent) {
        var variable = variable(scope, symbol, position);
        line(indent, variable.java() + " = " + typed(value, variable.type(), scope, position) + ";");
    }

    private void bind(Bind bind, Scope scope, String indent) {
        scope.requireNew(bind.symbol(), bind.position());
        var cursor = cursor(bind.target(), scope, false);
        if (STRING.equals(cursor.javaType())) {
            throw error(bind.position(), "A REFERENCE must bind a complex XSD element in this profile");
        }
        var reference = local("reference");
        line(indent, "var " + reference + " = requireReference(" + cursor.java() + ", "
                + literal(location(bind.position()) + " REFERENCE target is absent") + ");");
        scope.references().put(bind.symbol(), cursor.withJava(reference));
    }

    private void append(Append append, Scope scope, String indent) {
        if (append.alias() != null) {
            throw error(append.position(), "CREATE AS changes a REFERENCE; instead bind a fresh explicit [<] reference");
        }
        var parent = cursor(append.parent(), scope, true);
        if (!parent.output()) {
            throw error(append.position(), "CREATE LASTCHILD may only append to output XML");
        }
        var path = extend(parent.path(), name(append.child()));
        var binding = step(parent, path, append.position());
        if (!binding.collection() || STRING.equals(binding.javaType())) {
            throw error(append.position(), "CREATE LASTCHILD requires a repeated complex XSD element: " + path);
        }
        var list = local("children");
        line(indent, "var " + list + " = " + parent.java() + "." + binding.getter() + "();");
        if (binding.maxOccurs() >= 0) {
            line(indent, "if (" + list + ".size() >= " + binding.maxOccurs() + ") {");
            line(indent + "    ", "throw new IllegalStateException("
                    + literal(location(append.position()) + " CREATE LASTCHILD exceeds XSD maxOccurs for " + path)
                    + ");");
            line(indent, "}");
        }
        line(indent, list + ".add(new " + binding.javaType() + "());");
    }

    private boolean requiredInput(Ref reference, Scope scope) {
        if (reference.steps().stream().anyMatch(step -> step.index() != null)) {
            return false;
        }
        var input = cursor(reference, scope, false);
        if (input.output() || !STRING.equals(input.javaType())) {
            return false;
        }
        int prefixSize = reference.root() == Root.ALIAS
                ? scope.references().get(reference.symbol()).path().size() - 1 : 0;
        var steps = input.model().nodes().get(input.path()).steps();
        return steps.subList(prefixSize, steps.size()).stream()
                .allMatch(step -> step.minOccurs() == 1 && !step.collection());
    }

    private RowCopy rowCopy(Assign assign, Scope scope) {
        if (assign.valueOnly() && !definitelyPresent(assign.value(), ref -> requiredInput(ref, scope))) {
            throw error(assign.position(), "SET VALUE can evaluate to NULL; the DTO cannot preserve an empty XML "
                    + "element with a NULL value. Use manual mapping for this assignment");
        }
        if (!directMember(assign.target())) {
            return null;
        }
        var target = scope.references().get(assign.target().symbol());
        if (target == null || !target.output()) {
            return null;
        }
        var sources = new ArrayList<Parameter>();
        if (!rowInputs(assign.value(), scope, sources) || sources.isEmpty()
                || ROW_TYPE.equals(sources.getFirst().javaType())) {
            return null;
        }
        var output = member(target, assign.target());
        if (output.collection() || !STRING.equals(output.javaType())) {
            return null;
        }
        String to = javaProperty(output.setter(), assign.position());
        var first = sources.getFirst();
        if (assign.value() instanceof Read read) {
            var input = member(scope.references().get(read.path().symbol()), read.path());
            if (input.collection() || !STRING.equals(input.javaType())) {
                return null;
            }
            return new RowCopy(first, target, javaProperty(input.setter(), read.path().position()), to, null, null);
        }
        var context = sources.size() == 2 ? sources.getLast() : null;
        String calculation = typed(assign.value(), Type.TEXT, scope, assign.position());
        return new RowCopy(first, target, ".", to, calculation, context);
    }

    private boolean rowInputs(Value value, Scope scope, List<Parameter> sources) {
        return switch (value) {
            case Text ignored -> true;
            case NullValue ignored -> true;
            case Trim trim -> rowInputs(trim.source(), scope, sources);
            case Substring substring -> rowInputs(substring.source(), scope, sources);
            case Coalesce coalesce -> coalesce.arguments().stream().allMatch(item -> rowInputs(item, scope, sources));
            case RowRead read -> {
                var row = new Parameter(ROW_TYPE, rows.get(read.symbol()));
                if (!sources.contains(row)) {
                    sources.add(row);
                }
                yield sources.size() <= 2;
            }
            case Read read -> {
                if (!directMember(read.path())) {
                    yield false;
                }
                var from = scope.references().get(read.path().symbol());
                if (from == null || from.output()) {
                    yield false;
                }
                var parameter = new Parameter(from.javaType(), from.java());
                if (!sources.contains(parameter)) {
                    if (!sources.isEmpty() && ROW_TYPE.equals(sources.getFirst().javaType())) {
                        sources.addFirst(parameter);
                    } else {
                        sources.add(parameter);
                    }
                }
                yield sources.size() <= 2;
            }
            default -> false;
        };
    }

    private static boolean directMember(Ref ref) {
        return ref.root() == Root.ALIAS && ref.steps().size() == 1 && ref.steps().getFirst().index() == null;
    }

    private static NodeStep member(Cursor owner, Ref ref) {
        return step(owner, extend(owner.path(), name(ref.steps().getFirst().segment())), ref.position());
    }

    private int copyFields(List<Statement> statements, int start, RowCopy first, Scope scope, String indent) {
        var fields = new LinkedHashMap<String, RowCopy>();
        fields.put(first.to(), first);
        Parameter context = first.context();
        int end = start + 1;
        while (end < statements.size() && statements.get(end) instanceof Assign assign) {
            var copy = rowCopy(assign, scope);
            if (copy == null || !first.source().equals(copy.source()) || !first.target().equals(copy.target())
                || context != null && copy.context() != null && !context.equals(copy.context())
                || fields.putIfAbsent(copy.to(), copy) != null) {
                break;
            }
            if (copy.context() != null) {
                context = copy.context();
            }
            end++;
        }
        String method = local("mapRow");
        String inputs = first.source().java() + (context == null ? "" : ", " + context.java());
        String parameters = first.source().javaType() + " " + first.source().java();
        if (context != null) {
            parameters += ", @org.mapstruct.Context " + context.javaType() + " " + context.java();
        }
        line(indent, method + "(" + inputs + ", " + first.target().java() + ");");
        rowMethods.append("\n    @org.mapstruct.BeanMapping(ignoreByDefault = true)\n");
        var qualifiers = new StringBuilder();
        for (var copy : fields.values()) {
            rowMethods.append("    @org.mapstruct.Mapping(target = ").append(literal(copy.to()))
                .append(", source = ").append(literal(copy.from()));
            if (copy.calculation() != null) {
                String name = method + Character.toUpperCase(copy.to().charAt(0)) + copy.to().substring(1);
                rowMethods.append(", qualifiedByName = ").append(literal(name));
                qualifiers.append("\n    @org.mapstruct.Named(").append(literal(name)).append(")\n")
                    .append("    protected java.lang.String ").append(name).append('(').append(parameters)
                    .append(") {\n        return ").append(copy.calculation()).append(";\n    }\n");
            }
            rowMethods.append(")\n");
        }
        rowMethods.append("    protected abstract void ").append(method).append("(").append(parameters)
            .append(", @org.mapstruct.MappingTarget ").append(first.target().javaType()).append(" target);\n")
            .append(qualifiers);
        return end - 1;
    }

    private void assign(Assign assign, Scope scope, String indent) {
        var reference = assign.target();
        var last = reference.steps().isEmpty() ? null : reference.steps().getLast();
        if (last == null || last.index() != null) {
            throw error(assign.position(), "SET requires a singleton xs:string field on the output schema");
        }
        var parentRef = prefix(reference, reference.steps().size() - 1);
        var parent = cursor(parentRef, scope, true);
        if (!parent.output()) {
            throw error(assign.position(), "SET may only write output XML");
        }
        var path = extend(parent.path(), name(last.segment()));
        var binding = step(parent, path, assign.position());
        if (binding.collection() || !STRING.equals(binding.javaType())) {
            throw error(assign.position(), "SET requires a singleton xs:string field on the output schema: " + path);
        }
        var key = new WriteKey(parent.javaType(), javaProperty(binding.setter(), assign.position()));
        var apply = writes.computeIfAbsent(key, ignored -> "apply" + writes.size());
        var evaluated = local("text");
        line(indent, "java.lang.String " + evaluated + " = "
                + typed(assign.value(), Type.TEXT, scope, assign.position()) + ";");
        line(indent, "if (" + evaluated + " != null) {");
        line(indent + "    ", apply + "(new " + scalarType + "(" + evaluated + "), " + parent.java() + ");");
        var existing = cursor(parentRef, scope, false);
        line(indent, "} else {");
        var owner = local("existing");
        line(indent + "    ", "var " + owner + " = " + existing.java() + ";");
        line(indent + "    ", "if (" + owner + " != null) {");
        line(indent + "        ", apply + "(new " + scalarType + "(null), " + owner + ");");
        line(indent + "    ", "}");
        line(indent, "}");
    }

    private Collection collection(Ref reference, Scope scope) {
        if (reference.steps().isEmpty() || reference.steps().getLast().index() != Selection.ALL) {
            throw error(reference.position(), "A collection reference must end with []");
        }
        var parent = cursor(prefix(reference, reference.steps().size() - 1), scope, false);
        var path = extend(parent.path(), name(reference.steps().getLast().segment()));
        var binding = step(parent, path, reference.position());
        if (!binding.collection()) {
            throw error(reference.position(), "The XSD element is not repeatable: " + path);
        }
        return new Collection(parent, path, binding);
    }

    private Cursor cursor(Ref reference, Scope scope, boolean creating) {
        var steps = reference.steps();
        Cursor result;
        int offset;
        if (reference.root() == Root.ALIAS) {
            result = scope.references().get(reference.symbol());
            if (result == null) {
                throw error(reference.position(), "Unknown XML reference: " + reference.symbol());
            }
            offset = 0;
        } else {
            var output = reference.root() == Root.OUTPUT;
            var model = output ? target : source;
            offset = !output && soap(steps, model.root()) ? 2 : 0;
            if (steps.size() <= offset || steps.get(offset).index() != null
                    || !name(steps.get(offset).segment()).equals(model.root())) {
                throw error(reference.position(), "Expected an exact XML root of " + model.root());
            }
            result = new Cursor(model, output, List.of(model.root()), model.javaType(), output ? "target" : "input");
            offset++;
        }
        for (int i = offset; i < steps.size(); i++) {
            var segment = steps.get(i);
            var path = extend(result.path(), name(segment.segment()));
            var binding = step(result, path, reference.position());
            var get = getter(result, binding);
            var index = segment.index();
            var ensure = creating && result.output();
            String access;
            if (binding.collection()) {
                var items = "items(" + result.java() + ", " + get + ")";
                access = switch (index) {
                    case Selection choice when choice == Selection.LAST -> "last(" + items + ")";
                    case At at -> index(items, at, scope, reference.position());
                    case null, default -> throw error(reference.position(),
                            "Repeated XSD element requires an explicit item index here: " + path);
                };
                if (ensure) {
                    access = "requireReference(" + access + ", "
                            + literal(location(reference.position()) + " Indexed target element is absent: " + path)
                            + ")";
                }
            } else if (index != null) {
                throw error(reference.position(), "Index on a singleton XSD element: " + path);
            } else if (ensure && !STRING.equals(binding.javaType())) {
                access = "ensure(" + result.java() + ", " + get + ", " + result.javaType() + "::"
                        + binding.setter() + ", " + binding.javaType() + "::new)";
            } else {
                access = "child(" + result.java() + ", " + get + ")";
            }
            result = new Cursor(result.model(), result.output(), path, binding.javaType(), access);
        }
        return result;
    }

    private String index(String items, At at, Scope scope, Position position) {
        if (at.index() instanceof IntegerValue number && number.value() < 1L
                || at.index() instanceof NullValue) {
            throw error(position, "Expected a non-null one-based index");
        }
        return "at(" + items + ", " + typed(at.index(), Type.INTEGER, scope, position) + ", "
                + literal(location(position) + " expected a non-null one-based index") + ")";
    }

    private static NodeStep step(Cursor owner, List<QName> path, Position position) {
        var node = owner.model().nodes().get(path);
        if (node == null) {
            throw error(position, "Unbound " + (owner.output() ? "output" : "input") + " XSD path: " + path);
        }
        return node.steps().getLast();
    }

    private String condition(Condition condition, Scope scope) {
        var left = expression(condition.left(), scope, condition.position());
        var right = expression(condition.right(), scope, condition.position());
        var op = condition.operator();
        if (left.type() == Type.NULL && right.type() == Type.NULL) {
            return "false";
        }
        if (left.type() != Type.NULL && right.type() != Type.NULL && left.type() != right.type()) {
            throw error(condition.position(), "Cannot compare XML string and INTEGER in loop mapping");
        }
        boolean numeric = left.type() == Type.INTEGER || right.type() == Type.INTEGER;
        var operation = switch (op) {
            case "=" -> "eq";
            case "<>", "!=" -> "ne";
            case "<" -> "lt";
            case "<=" -> "le";
            case ">" -> "gt";
            case ">=" -> "ge";
            default -> throw error(condition.position(), "Unsupported comparison: " + op);
        };
        if (!numeric && !operation.equals("eq") && !operation.equals("ne")) {
            throw error(condition.position(), "Only equality/inequality is supported for XML strings");
        }
        return (numeric ? "numberCompare(" : "textCompare(") + left.java() + ", " + right.java() + ", "
                + literal(operation) + ")";
    }

    private String typed(Value value, Type expected, Scope scope, Position position) {
        var expression = expression(value, scope, position);
        if (expression.type() != expected && expression.type() != Type.NULL) {
            throw error(position, "Expected " + expected + " but found " + expression.type());
        }
        return expression.java();
    }

    private Expression expression(Value value, Scope scope, Position position) {
        return switch (value) {
            case Text text -> new Expression(literal(text.value()), Type.TEXT);
            case IntegerValue number -> new Expression(number.value() + "L", Type.INTEGER);
            case NullValue ignored -> new Expression("null", Type.NULL);
            case Variable variable -> variable(scope, variable.symbol(), position);
            case CharacterVariable variable -> variable(scope, variable.symbol(), position);
            case RowRead read -> {
                var row = rows.get(read.symbol());
                if (row == null) {
                    throw error(position, "Unknown ROW lookup: " + read.symbol());
                }
                yield new Expression("(" + row + " == null ? null : " + row + ".get(" + literal(read.column())
                        + "))", Type.TEXT);
            }
            case Cardinality cardinality -> new Expression("(long) "
                    + collection(cardinality.collection(), scope).read() + ".size()", Type.INTEGER);
            case Read read -> {
                var cursor = cursor(read.path(), scope, false);
                if (!STRING.equals(cursor.javaType())) {
                    throw error(position, "A scalar XML read requires an xs:string element: " + cursor.path());
                }
                yield new Expression(cursor.java(), Type.TEXT);
            }
            case EnvironmentRead read -> {
                var paths = environment.keys(read.path(), position);
                if (paths.contains("")) {
                    throw error(position, "Cannot read the Environment root as a scalar");
                }
                paths.stream().filter(key -> !environment.written(key)).forEach(environmentKeys::add);
                yield new Expression("workEnvironment.read(" + arguments(read.path()) + ")", Type.TEXT);
            }
            case Coalesce coalesce -> {
                var expressions = coalesce.arguments().stream()
                    .map(argument -> argument instanceof NullValue ? "(java.lang.String) null"
                        : typed(argument, Type.TEXT, scope, position))
                    .toList();
                yield new Expression(EsqlFieldMappings.coalesce(expressions,
                    coalesce.arguments().getLast() instanceof Text), Type.TEXT);
            }
            case Trim trim -> {
                strings.require(EsqlMapping.Op.TRIM);
                yield new Expression("trim(" + typed(trim.source(), Type.TEXT, scope, position) + ")", Type.TEXT);
            }
            case Substring substring -> {
                strings.require(EsqlMapping.Op.SUBSTRING);
                yield new Expression("substring(" + typed(substring.source(), Type.TEXT, scope, position)
                    + ", " + substring.start() + ", " + substring.length() + ")", Type.TEXT);
            }
            case Arithmetic arithmetic -> {
                var operator = switch (arithmetic.operator()) {
                    case "+" -> "add";
                    case "-" -> "subtract";
                    default -> throw error(position, "Unsupported INTEGER operator: " + arithmetic.operator());
                };
                var left = typed(arithmetic.left(), Type.INTEGER, scope, position);
                var right = typed(arithmetic.right(), Type.INTEGER, scope, position);
                yield new Expression(operator + "(" + left + ", " + right + ")", Type.INTEGER);
            }
        };
    }

    private void validate(Model model, List<QName> parent, String receiver, String indent) {
        for (var entry : model.nodes().entrySet()) {
            var path = entry.getKey();
            if (path.size() != parent.size() + 1 || !path.subList(0, parent.size()).equals(parent)) {
                continue;
            }
            var binding = entry.getValue().steps().getLast();
            var variable = local(binding.collection() ? "validatedList" : "validated");
            line(indent, "var " + variable + " = " + receiver + "." + binding.getter() + "();");
            var message = literal("Output XSD occurrence constraint failed for " + path);
            if (binding.collection()) {
                var item = local("validatedItem");
                line(indent, "checkOccurs(" + variable + ".size(), " + binding.minOccurs() + ", "
                        + binding.maxOccurs() + ", " + message + ");");
                line(indent, "for (var " + item + " : " + variable + ") {");
                line(indent + "    ", "requireReference(" + item + ", " + message + ");");
                validate(model, path, item, indent + "    ");
                line(indent, "}");
            } else if (binding.minOccurs() > 0) {
                line(indent, "requireReference(" + variable + ", " + message + ");");
                validate(model, path, variable, indent);
            } else if (!STRING.equals(binding.javaType())) {
                line(indent, "if (" + variable + " != null) {");
                validate(model, path, variable, indent + "    ");
                line(indent, "}");
            }
        }
    }

    private void writeMethods() {
        for (var entry : writes.entrySet()) {
            var key = entry.getKey();
            line("", "");
            line("    ", "@org.mapstruct.BeanMapping(ignoreByDefault = true, nullValuePropertyMappingStrategy = "
                    + "org.mapstruct.NullValuePropertyMappingStrategy.SET_TO_NULL)");
            line("    ", "@org.mapstruct.Mapping(target = " + literal(key.property()) + ", source = \"value\")");
            line("    ", "protected abstract void " + entry.getValue() + "(" + scalarType + " scalar, "
                    + "@org.mapstruct.MappingTarget " + key.owner() + " target);");
        }
        if (!writes.isEmpty()) {
            line("", "");
            line("    ", "protected static final class " + scalarType + " {");
            line("        ", "public final java.lang.String value;");
            line("", "");
            line("        ", scalarType + "(java.lang.String value) {");
            line("            ", "this.value = value;");
            line("        ", "}");
            line("    ", "}");
        }
    }

    private static String javaProperty(String setter, Position position) {
        if (setter == null || !setter.startsWith("set") || setter.length() < 4) {
            throw error(position, "Expected an XJC scalar setter");
        }
        var suffix = setter.substring(3);
        if (suffix.length() > 1 && Character.isUpperCase(suffix.charAt(0))
                && Character.isUpperCase(suffix.charAt(1))) {
            return suffix;
        }
        return Character.toLowerCase(suffix.charAt(0)) + suffix.substring(1);
    }

    private static boolean soap(List<Step> steps, QName root) {
        if (steps.size() < 3 || steps.getFirst().index() != null || steps.get(1).index() != null) {
            return false;
        }
        var envelope = name(steps.getFirst().segment());
        return !envelope.equals(root) && SOAP_NAMESPACES.contains(envelope.getNamespaceURI())
                && envelope.getLocalPart().equals("Envelope")
                && name(steps.get(1).segment()).equals(new QName(envelope.getNamespaceURI(), "Body"))
                && name(steps.get(2).segment()).equals(root);
    }

    private static Ref prefix(Ref ref, int size) {
        return new Ref(ref.position(), ref.root(), ref.symbol(), ref.steps().subList(0, size));
    }

    private static String getter(Cursor cursor, NodeStep step) {
        return cursor.javaType() + "::" + step.getter();
    }

    private static QName name(Segment segment) {
        return new QName(segment.namespace(), segment.name());
    }

    private static List<QName> extend(List<QName> elements, QName child) {
        var expanded = new ArrayList<>(elements);
        expanded.add(child);
        return List.copyOf(expanded);
    }

    private static Expression variable(Scope scope, String symbol, Position position) {
        var value = scope.variables().get(symbol);
        if (value == null) {
            throw error(position, "Unknown local variable: " + symbol);
        }
        return value;
    }

    private static IllegalArgumentException error(Position position, String detail) {
        return new IllegalArgumentException(location(position) + " " + detail);
    }

    private static String location(Position position) {
        return "ESQL %d:%d:".formatted(position.line(), position.column());
    }

    private String local(String prefix) {
        return prefix + (++sequence);
    }

    private void line(String indent, String text) {
        code.append(indent).append(text).append('\n');
    }

    private static String literal(String text) {
        var out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 32 || c > 126) {
                        out.append("\\u%04x".formatted((int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static final String HELPERS = """

            private static <P, C> C child(P parent, java.util.function.Function<P, C> getter) {
                return parent == null ? null : getter.apply(parent);
            }

            private static <P, C> java.util.List<C> items(P parent,
                    java.util.function.Function<P, java.util.List<C>> getter) {
                return parent == null ? java.util.List.of() : getter.apply(parent);
            }

            private static <T> T at(java.util.List<T> items, java.lang.Long index, java.lang.String message) {
                if (index == null || index < 1L) {
                    throw new IllegalStateException(message);
                }
                return index <= items.size() ? items.get(index.intValue() - 1) : null;
            }

            private static <T> T last(java.util.List<T> items) {
                return items.isEmpty() ? null : items.get(items.size() - 1);
            }

            private static <P, C> C ensure(P parent, java.util.function.Function<P, C> getter,
                    java.util.function.BiConsumer<P, C> setter, java.util.function.Supplier<C> factory) {
                var current = getter.apply(parent);
                if (current == null) {
                    current = factory.get();
                    setter.accept(parent, current);
                }
                return current;
            }

            private static <T> T requireReference(T value, java.lang.String message) {
                if (value == null) {
                    throw new IllegalStateException(message);
                }
                return value;
            }

            private static void checkOccurs(int size, int min, int max, java.lang.String message) {
                if (size < min || max >= 0 && size > max) {
                    throw new IllegalStateException(message);
                }
            }

            private static java.lang.Long add(java.lang.Long left, java.lang.Long right) {
                return left == null || right == null ? null : java.lang.Math.addExact(left, right);
            }

            private static java.lang.Long subtract(java.lang.Long left, java.lang.Long right) {
                return left == null || right == null ? null : java.lang.Math.subtractExact(left, right);
            }

            private static boolean numberCompare(java.lang.Long left, java.lang.Long right,
                    java.lang.String operation) {
                if (left == null || right == null) {
                    return false;
                }
                int order = java.lang.Long.compare(left, right);
                return switch (operation) {
                    case "eq" -> order == 0;
                    case "ne" -> order != 0;
                    case "lt" -> order < 0;
                    case "le" -> order <= 0;
                    case "gt" -> order > 0;
                    case "ge" -> order >= 0;
                    default -> throw new IllegalArgumentException(operation);
                };
            }

            private static boolean textCompare(java.lang.String left, java.lang.String right,
                    java.lang.String operation) {
                if (left == null || right == null) {
                    return false;
                }
                return operation.equals("eq") == left.equals(right);
            }
        """;
}
