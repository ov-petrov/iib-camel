package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel;

import javax.lang.model.SourceVersion;
import java.util.*;

public final class EsqlXsdMapStructGenerator {

    private static final String STRING = "java.lang.String";
    private static final Set<String> INVALID_TYPE_NAMES = Set.of("var", "yield", "record", "sealed", "permits");

    public record Field(List<Step> steps, boolean required) {
        public Field {
            steps = List.copyOf(steps);
        }

        static Field from(XsdDtoModel.Field field) {
            var steps = field.steps().stream()
                .map(step -> new Step(step.getter(), step.setter(), step.javaType(), step.required())).toList();
            return new Field(steps, field.required());
        }
    }

    public record Step(String getter, String setter, String javaType, boolean required) {
    }

    private final Map<Path, Field> bindings = new LinkedHashMap<>();
    private final Map<Path, String> computed = new LinkedHashMap<>();
    private final Map<EsqlOutputTree, String> presenceFlags = new LinkedHashMap<>();
    private final Map<Path, List<EsqlOutputTree>> containers = new LinkedHashMap<>();
    private final EsqlOutputTree output = new EsqlOutputTree();
    private final String outputType;
    private final StringBuilder source = new StringBuilder();
    private final Map<Assign, XsdSubtreeCopy> copies;
    private final EsqlLookupPlan lookups;
    private final Map<Lookup, String> lookupMethods = new LinkedHashMap<>();
    private final EsqlFieldMappings mappings;
    private final Map<String, String> rows = new LinkedHashMap<>();
    private boolean workspace;
    private final Map<String, String> characterLocals = new LinkedHashMap<>();
    private final Map<String, String> localNames = new LinkedHashMap<>();

    private EsqlXsdMapStructGenerator(String inputType, String outputType,
                                      Map<Path, Field> inputBindings, Map<Path, Field> outputBindings,
                                      Map<Assign, XsdSubtreeCopy> copies, EsqlLookupPlan lookups) {
        this.copies = copies;
        this.lookups = lookups;
        lookups.hooks().forEach(hook -> lookupMethods.put(hook.lookup(), hook.method()));
        this.outputType = outputType;
        mappings = new EsqlFieldMappings(inputType, bindings::get);

        for (var entry : ordered(inputBindings, Root.INPUT)) {
            bindings.put(entry.getKey(), entry.getValue());
        }
        for (var entry : ordered(outputBindings, Root.OUTPUT)) {
            containers.put(entry.getKey(), output.add(entry.getValue()));
            bindings.put(entry.getKey(), entry.getValue());
        }
    }

    public static String generate(Program program, String packageName, String mapperName, String inputType,
                                  String outputType, Map<Path, Field> input, Map<Path, Field> output) {
        return generate(program, packageName, mapperName, inputType, outputType, input, output, Map.of(), false,
                EsqlLookupPlan.build(program, packageName, mapperName), null);
    }

    static String generate(Program program, String packageName, String mapperName, String inputType,
                           String outputType, Map<Path, Field> input, Map<Path, Field> output,
                           Map<Assign, XsdSubtreeCopy> copies, boolean environment, EsqlLookupPlan lookups,
                           EsqlLoopGenerator.Continuation loops) {
        if (packageName == null || !SourceVersion.isName(packageName)) {
            throw new IllegalArgumentException("Invalid package name: " + packageName);
        }
        requireIdentifier(mapperName, "mapper");
        if (INVALID_TYPE_NAMES.contains(mapperName)) {
            throw new IllegalArgumentException("Invalid mapper name: " + mapperName);
        }
        requireType(inputType);
        requireType(outputType);
        return new EsqlXsdMapStructGenerator(inputType, outputType, input, output, copies, lookups)
                .render(program, packageName, mapperName, inputType, environment, loops);
    }

    private static List<Map.Entry<Path, Field>> ordered(Map<Path, Field> bindings, Root expected) {
        for (var entry : bindings.entrySet()) {
            var path = entry.getKey();
            var field = entry.getValue();
            if (path == null || path.root() != expected || path.segments().isEmpty()
                    || path.segments().stream().anyMatch(segment -> segment.namespace() == null
                            || segment.name() == null || segment.name().isBlank())) {
                throw new IllegalArgumentException("Invalid " + expected + " binding path: " + path);
            }
            if (field == null || field.steps().isEmpty()) {
                throw new IllegalArgumentException("Missing Java access path: " + path);
            }
            for (int i = 0; i < field.steps().size(); i++) {
                var step = field.steps().get(i);
                requireIdentifier(step.getter(), "getter");
                if (!step.getter().startsWith("get") || step.getter().length() == 3) {
                    throw new IllegalArgumentException("Not a JavaBean getter: " + step.getter());
                }
                if (expected == Root.OUTPUT) {
                    requireIdentifier(step.setter(), "setter");
                    if (!step.setter().startsWith("set") || step.setter().length() == 3) {
                        throw new IllegalArgumentException("Not a JavaBean setter: " + step.setter());
                    }
                }
                requireType(step.javaType());
                if (STRING.equals(step.javaType()) != (i == field.steps().size() - 1)) {
                    throw new IllegalArgumentException("Expected a String leaf through nested JavaBeans: " + path);
                }
            }
        }
        return bindings.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(EsqlXsdMapStructGenerator::comparePaths))
                .toList();
    }

    private static int comparePaths(Path left, Path right) {
        var comparator = Comparator.comparing(EsqlMapping.Segment::namespace)
                .thenComparing(EsqlMapping.Segment::name);
        int limit = Math.min(left.segments().size(), right.segments().size());
        for (int i = 0; i < limit; i++) {
            int comparison = comparator.compare(left.segments().get(i), right.segments().get(i));
            if (comparison != 0) {
                return comparison;
            }
        }
        return Integer.compare(left.segments().size(), right.segments().size());
    }

    private static void requireType(String name) {
        if (name == null || !name.contains(".") || !SourceVersion.isName(name)
                || INVALID_TYPE_NAMES.contains(name.substring(name.lastIndexOf('.') + 1))) {
            throw new IllegalArgumentException("Invalid qualified Java type: " + name);
        }
    }

    private static void requireIdentifier(String name, String description) {
        if (name == null || !SourceVersion.isIdentifier(name) || SourceVersion.isKeyword(name)
                || name.codePoints().anyMatch(Character::isIdentifierIgnorable)) {
            throw new IllegalArgumentException("Invalid Java " + description + ": " + name);
        }
    }

    private String render(Program program, String packageName, String mapperName, String inputType, boolean environment,
                          EsqlLoopGenerator.Continuation loops) {
        classify(program.statements(), true);
        var independent = mappings.group(select(program.statements(), true));
        var ordered = select(program.statements(), false);
        var tail = loops == null ? null : loops.render(mapperName, localNames, rows, mappings.strings);
        boolean needsEnvironment = environment || (loops != null && !loops.environmentKeys().isEmpty());
        String valuesType = mapperName + "Values";
        boolean hasValues = !computed.isEmpty();
        source.append("    public final ").append(outputType).append(" map(")
                .append(inputType).append(" input")
                .append(needsEnvironment ? ", java.util.Map<java.lang.String, java.lang.String> environment" : "")
                .append(lookupMethods.isEmpty() ? "" : ", " + lookups.repositoryType() + " lookups")
                .append(") {\n")
            .append("        java.util.Objects.requireNonNull(input, \"input\");\n");
        if (hasValues) {
            source.append("        var computed = new ").append(valuesType).append("();\n");
        }
        rows.values().forEach(name -> source.append("        java.util.Map<java.lang.String, java.lang.String> ")
            .append(name).append(" = null;\n"));
        workspace = usesWorkspace(ordered) || (tail != null && tail.usesEnvironment());
        if (workspace) {
            if (mapperName.equals("WorkEnvironment")) {
                throw new IllegalArgumentException("Mapper name conflicts with generated WorkEnvironment class");
            }
            source.append("        var workEnvironment = new WorkEnvironment(")
                    .append(needsEnvironment ? "environment" : "null").append(");\n");
        }
        if (!lookupMethods.isEmpty()) {
            source.append("        java.util.Objects.requireNonNull(lookups, \"lookups\");\n");
        }
        statements(ordered, "        ");
        String cleanup = output.cleanup();
        boolean materialize = !cleanup.isEmpty() || tail != null;
        source.append(materialize ? "        var target = " : "        return ")
            .append("mapFields(input").append(hasValues ? ", computed" : "").append(");\n");
        if (materialize) {
            source.append(cleanup);
            if (tail != null) {
                source.append(tail.body());
            }
            source.append("        return target;\n");
        }
        source.append("    }\n\n    @BeanMapping(ignoreByDefault = true)\n");
        mappings.appendGrouped(source, independent, hasValues, false, false);
        computed.forEach((path, member) -> source.append("    @Mapping(target = \"")
            .append(EsqlFieldMappings.target(bindings.get(path))).append("\", source = \"computed.")
            .append(member).append("\")\n"));
        source.append("    protected abstract ").append(outputType).append(" mapFields(")
            .append(inputType).append(" input").append(hasValues ? ", " + valuesType + " computed" : "")
            .append(");\n").append(mappings.methods());

        if (workspace) {
            EsqlEnvironmentJava.appendTo(source);
        }
        lookups.hooks().forEach(this::renderLookup);
        if (tail != null) {
            source.append(tail.helpers());
        }
        if (hasValues) {
            source.append("\n    protected static final class ").append(valuesType).append(" {\n");
            computed.values().forEach(name -> source.append("        public java.lang.String ").append(name).append(";\n"));
            presenceFlags.values().forEach(name -> source.append("        private boolean ").append(name).append(";\n"));
            source.append("    }\n");
        }
        return mappings.mapper(packageName, mapperName, source);
    }

    private void classify(List<Statement> statements, boolean independent) {
        for (var statement : statements) {
            var position = statement.position();
            switch (statement) {
                case Assign assign -> {
                    var copy = copies.get(assign);
                    if (copy != null) {
                        copy.fields().forEach(field -> compute(field.target(), position));
                    } else {
                        bound(assign.target(), position);
                        if (!independent(assign.value(), position) || !independent) {
                            compute(assign.target(), position);
                        }
                    }
                }
                case Branch branch -> {
                    boolean pure = independent(branch.condition(), position);
                    classify(branch.whenTrue(), independent && pure);
                    classify(branch.whenFalse(), independent && pure);
                }
                case EsqlMapping.AssignRow row -> {
                    rowName(row.symbol());
                    independent(row.lookup(), position);
                }
                case DeclareString declaration -> {
                    localNames.computeIfAbsent(declaration.symbol(), key -> "localCharacter" + localNames.size());
                    independent(declaration.initial(), position);
                }
                case AssignString assign -> independent(assign.value(), position);
                case EnvironmentAssign assign -> independent(assign.value(), position);
                case EnvironmentBind ignored -> {
                }
                case EnvironmentCreate ignored -> {
                }
            }
        }
    }

    private boolean independent(Value value, Position position) {
        return switch (value) {
            case Text ignored -> true;
            case NullValue ignored -> true;
            case Coalesce coalesce -> independent(coalesce.arguments(), position);
            case EsqlMapping.Operation operation -> independent(operation.arguments(), position);
            case EsqlMapping.RowRead row -> {
                rowName(row.symbol());
                yield false;
            }
            case Read read -> {
                bound(read.path(), position);
                if (read.path().root() == Root.OUTPUT) {
                    compute(read.path(), position);
                }
                yield read.path().root() == Root.INPUT;
            }
            case Lookup lookup -> {
                lookup.keys().forEach(key -> independent(key.value(), lookup.position()));
                yield false;
            }
            default -> false;
        };
    }

    private boolean independent(List<Value> arguments, Position position) {
        boolean pure = true;
        for (var argument : arguments) {
            pure &= independent(argument, position);
        }
        return pure;
    }

    private String rowName(String symbol) {
        return rows.computeIfAbsent(symbol, key -> "row" + rows.size());
    }

    private void compute(Path path, Position position) {
        computed.computeIfAbsent(path, key -> mappings.uniqueName("value", bound(key, position)));
    }

    private List<Statement> select(List<Statement> statements, boolean independent) {
        var selected = new ArrayList<Statement>();
        for (var statement : statements) {
            if (statement instanceof Branch branch) {
                var yes = select(branch.whenTrue(), independent);
                var no = select(branch.whenFalse(), independent);
                if (!yes.isEmpty() || !no.isEmpty()) {
                    selected.add(new Branch(branch.position(), branch.condition(), yes, no));
                }
            } else if (statement instanceof Assign assign) {
                if (independent == (!copies.containsKey(assign) && !computed.containsKey(assign.target()))) {
                    selected.add(assign);
                }
            } else if (!independent) {
                selected.add(statement);
            }
        }
        return selected;
    }

    private void renderLookup(EsqlLookupPlan.Hook hook) {
        source.append("\n    private static ").append(EsqlLookupPlan.resultType(hook.lookup())).append(' ')
            .append(hook.method()).append('(')
                .append(lookups.repositoryType()).append(" lookups");
        var names = new ArrayList<String>();
        for (int i = 0; i < hook.lookup().keys().size(); i++) {
            String name = "key" + (i + 1);
            names.add(name);
            source.append(", java.lang.String ").append(name);
        }
        source.append(") {\n");
        if (hook.lookup().kind() != EsqlMapping.LookupKind.PROCEDURE) {
            source.append("        if (")
                .append(String.join(" || ", names.stream().map(name -> name + " == null").toList()))
                .append(") {\n            return ")
                .append(hook.lookup().kind() == EsqlMapping.LookupKind.EXISTS ? "false" : "null")
                .append(";\n        }\n");
        }
        source.append("        return lookups.").append(hook.method()).append('(')
                .append(String.join(", ", names)).append(");\n    }\n\n");
    }

    private static boolean usesWorkspace(List<Statement> statements) {
        for (var statement : statements) {
            if (statement instanceof EnvironmentBind || statement instanceof EnvironmentCreate
                    || statement instanceof EnvironmentAssign) {
                return true;
            }
            if (statement instanceof Branch branch
                    && (usesWorkspace(branch.whenTrue()) || usesWorkspace(branch.whenFalse()))) {
                return true;
            }
        }
        return false;
    }

    private static String arguments(EnvironmentPath path) {
        return EsqlEnvironmentJava.arguments(path.alias(), path.segments());
    }

    private void statements(List<Statement> statements, String indent) {
        var outerLocals = Set.copyOf(characterLocals.keySet());
        for (Statement statement : statements) {
            var position = statement.position();
            switch (statement) {
                case EsqlMapping.AssignRow row -> source.append(indent).append(rowName(row.symbol()))
                    .append(" = ").append(expression(row.lookup(), position)).append(";\n");
                case DeclareString declaration -> {
                    if (characterLocals.containsKey(declaration.symbol())) {
                        throw localError(position, "Duplicate CHARACTER local: " + declaration.symbol());
                    }
                    String initial = expression(declaration.initial(), position);
                    String name = localNames.get(declaration.symbol());
                    characterLocals.put(declaration.symbol(), name);
                    source.append(indent).append(STRING).append(' ').append(name).append(" = ")
                            .append(initial).append(";\n");
                }
                case AssignString assign -> source.append(indent)
                        .append(characterLocal(assign.symbol(), position)).append(" = ")
                        .append(expression(assign.value(), position)).append(";\n");
                case EnvironmentCreate create -> source.append(indent).append("workEnvironment.create(")
                        .append(create.alias() == null ? "null" : literal(create.alias())).append(", ")
                        .append(arguments(create.path())).append(");\n");
                case EnvironmentBind bind -> source.append(indent).append("workEnvironment.bind(")
                        .append(literal(bind.alias())).append(", ")
                        .append(arguments(bind.path())).append(");\n");
                case EnvironmentAssign assign -> source.append(indent).append("workEnvironment.write(")
                        .append(expression(assign.value(), position)).append(", ")
                        .append(arguments(assign.path())).append(");\n");
                case Assign assign -> {
                    var copy = copies.get(assign);
                    if (copy == null) {
                        scalar(assign, indent);
                    } else {
                        subtree(copy, indent);
                    }
                }
                case Branch branch -> {
                    source.append(indent).append("if (").append(expression(branch.condition(), position)).append(") {\n");
                    statements(branch.whenTrue(), indent + "    ");
                    if (!branch.whenFalse().isEmpty()) {
                        source.append(indent).append("} else {\n");
                        statements(branch.whenFalse(), indent + "    ");
                    }
                    source.append(indent).append("}\n");
                }
            }
        }
        characterLocals.keySet().retainAll(outerLocals);
    }

    private String characterLocal(String symbol, Position position) {
        var name = characterLocals.get(symbol);
        if (name == null) {
            throw localError(position, "Unknown CHARACTER local: " + symbol);
        }
        return name;
    }

    private static IllegalArgumentException localError(Position position, String detail) {
        return new IllegalArgumentException("ESQL %d:%d: %s".formatted(position.line(), position.column(), detail));
    }

    private void scalar(Assign assign, String indent) {
        var member = output(assign.target(), assign.position());
        var value = assign.value();
        if (value instanceof Coalesce coalesce && coalesce.arguments().size() > 2) {
            var arguments = coalesce.arguments();
            source.append(indent).append("{\n")
                    .append(indent).append("    java.lang.String selected = ")
                    .append(expression(arguments.getFirst(), assign.position())).append(";\n");
            for (var argument : arguments.subList(1, arguments.size())) {
                source.append(indent).append("    if (selected == null) {\n")
                        .append(indent).append("        selected = ")
                        .append(expression(argument, assign.position())).append(";\n")
                        .append(indent).append("    }\n");
            }
            source.append(indent).append("    ").append(member).append(" = selected;\n")
                    .append(indent).append("}\n");
        } else {
            source.append(indent).append(member).append(" = ")
                    .append(expression(value, assign.position())).append(";\n");
        }
    }

    private void subtree(XsdSubtreeCopy copy, String indent) {
        var visited = new HashSet<EsqlOutputTree>();
        for (var field : copy.fields()) {
            var chain = containers.get(field.target());
            var path = ((Read) field.value()).path();
            var steps = bound(path, field.position()).steps();
            for (int depth = Math.max(1, copy.outputDepth()); depth <= chain.size(); depth++) {
                var node = chain.get(depth - 1);
                if (visited.add(node)) {
                    int inputDepth = depth - copy.outputDepth() + copy.inputDepth();
                    source.append(indent).append("computed.").append(node.presenceFlag(presenceFlags)).append(" = ")
                            .append(presence(steps, inputDepth)).append(";\n");
                }
            }
            scalar(field, indent);
        }
    }

    private static String presence(List<Step> steps, int depth) {
        if (depth == 0) {
            return "true";
        }
        var checks = new ArrayList<String>();
        var expression = new StringBuilder("input");
        for (int i = 0; i < depth; i++) {
            expression.append('.').append(steps.get(i).getter()).append("()");
            checks.add(expression + " != null");
        }
        return String.join(" && ", checks);
    }

    private String expression(Value value, Position position) {
        return switch (value) {
            case EsqlMapping.Operation operation -> mappings.strings.render(operation,
                argument -> expression(argument, position));
            case EsqlMapping.RowRead row -> "(" + rowName(row.symbol()) + " == null ? null : "
                + rowName(row.symbol()) + ".get(" + literal(row.column()) + "))";
            case Text text -> literal(text.value());
            case NullValue ignored -> "(java.lang.String) null";
            case Variable variable -> characterLocal(variable.symbol(), position);
            case EnvironmentRead read -> workspace
                    ? "workEnvironment.read(" + arguments(read.path()) + ")"
                    : "environment.get(" + literal(read.key()) + ")";
            case Lookup lookup -> lookupMethods.get(lookup) + "(lookups, "
                    + String.join(", ", lookup.keys().stream()
                            .map(key -> expression(key.value(), lookup.position())).toList()) + ")";
            case Coalesce coalesce -> EsqlFieldMappings.coalesce(coalesce, argument -> expression(argument, position));
            case Read read -> read.path().root() == Root.OUTPUT
                    ? output(read.path(), position)
                : EsqlFieldMappings.readInput(bound(read.path(), position));
        };
    }

    private String output(Path path, Position position) {
        bound(path, position);
        return "computed." + computed.get(path);
    }

    private Field bound(Path path, Position position) {
        var field = bindings.get(path);
        if (field == null) {
            throw new IllegalArgumentException(position.line() + ":" + position.column()
                    + ": Unbound " + path.root() + " path: " + path);
        }
        return field;
    }

    static String literal(String text) {
        var result = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (Character.isISOControl(c)) {
                        result.append("\\%03o".formatted((int) c));
                    } else if (Character.isSurrogate(c)) {
                        result.append("\\u%04x".formatted((int) c));
                    } else {
                        result.append(c);
                    }
                }
            }
        }
        return result.append('"').toString();
    }
}
