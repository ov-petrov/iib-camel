package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.SourceVersion;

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
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.NullValue;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Variable;

public final class EsqlXsdMapStructGenerator {

    private static final String STRING = "java.lang.String";
    private static final Set<String> INVALID_TYPE_NAMES = Set.of("var", "yield", "record", "sealed", "permits");

    public record Field(List<Step> steps, boolean required) {
        public Field {
            steps = List.copyOf(steps);
        }
    }

    public record Step(String getter, String setter, String javaType, boolean required) {
    }

    private record Leaf(Step step, int index) {
    }

    private static final class Container {
        private final String javaType;
        private final int index;
        private final Map<String, Container> children = new LinkedHashMap<>();
        private final Map<String, Leaf> leaves = new LinkedHashMap<>();
        private final Step step;
        private boolean tracksPresence;

        private Container(String javaType, int index, Step step) {
            this.javaType = javaType;
            this.index = index;
            this.step = step;
        }

        private List<String> presenceChecks() {
            var result = new ArrayList<String>();
            if (tracksPresence) {
                result.add("state.present" + index);
            }
            leaves.values().forEach(leaf -> result.add("state.value" + leaf.index() + " != null"));
            children.values().forEach(child -> result.addAll(child.presenceChecks()));
            return result;
        }
    }

    private final Map<Path, Integer> reads = new LinkedHashMap<>();
    private final Map<Path, Integer> writes = new LinkedHashMap<>();
    private final List<Field> inputs = new ArrayList<>();
    private final StringBuilder source = new StringBuilder();
    private final Container output;
    private final String stateType;
    private final Map<Path, List<Container>> containers = new LinkedHashMap<>();
    private final Map<Assign, XsdSubtreeCopy> copies;
    private final EsqlLookupPlan lookups;
    private final Map<Lookup, String> lookupMethods = new LinkedHashMap<>();
    private int containerIndex = 1;
    private boolean workspace;
    private final Map<String, String> characterLocals = new LinkedHashMap<>();
    private int characterLocalIndex;

    private EsqlXsdMapStructGenerator(String mapperName, String outputType,
                                      Map<Path, Field> inputBindings, Map<Path, Field> outputBindings,
                                      Map<Assign, XsdSubtreeCopy> copies, EsqlLookupPlan lookups) {
        this.copies = copies;
        this.lookups = lookups;
        lookups.hooks().forEach(hook -> lookupMethods.put(hook.lookup(), hook.method()));
        stateType = mapperName + "State";
        output = new Container(outputType, 0, null);

        for (var entry : ordered(inputBindings, Root.INPUT)) {
            reads.put(entry.getKey(), inputs.size());
            inputs.add(entry.getValue());
        }
        for (var entry : ordered(outputBindings, Root.OUTPUT)) {
            int index = writes.size();
            containers.put(entry.getKey(), addOutput(entry.getValue(), index));
            writes.put(entry.getKey(), index);
        }
    }

    public static String generate(Program program, String packageName, String mapperName, String inputType,
                                  String outputType, Map<Path, Field> input, Map<Path, Field> output) {
        return generate(program, packageName, mapperName, inputType, outputType, input, output, Map.of(), false,
                EsqlLookupPlan.build(program, packageName, mapperName));
    }

    static String generate(Program program, String packageName, String mapperName, String inputType,
                           String outputType, Map<Path, Field> input, Map<Path, Field> output,
                           Map<Assign, XsdSubtreeCopy> copies, boolean environment, EsqlLookupPlan lookups) {
        if (packageName == null || !SourceVersion.isName(packageName)) {
            throw new IllegalArgumentException("Invalid package name: " + packageName);
        }
        requireIdentifier(mapperName, "mapper");
        if (INVALID_TYPE_NAMES.contains(mapperName)) {
            throw new IllegalArgumentException("Invalid mapper name: " + mapperName);
        }
        requireType(inputType);
        requireType(outputType);
        return new EsqlXsdMapStructGenerator(mapperName, outputType, input, output, copies, lookups)
                .render(program, packageName, mapperName, inputType, environment);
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

    private List<Container> addOutput(Field field, int leafIndex) {
        var path = new ArrayList<Container>();
        var container = output;
        for (int i = 0; i < field.steps().size(); i++) {
            var step = field.steps().get(i);
            String member = property(step.setter());
            if (container.leaves.containsKey(member)) {
                throw new IllegalArgumentException("Duplicate output Java member: " + member);
            }
            var child = container.children.get(member);
            if (i == field.steps().size() - 1) {
                if (child != null) {
                    throw new IllegalArgumentException("Conflicting output Java member: " + member);
                }
                container.leaves.put(member, new Leaf(step, leafIndex));
            } else if (child == null) {
                child = new Container(step.javaType(), containerIndex++, step);
                container.children.put(member, child);
                container = child;
            } else {
                if (!child.step.equals(step)) {
                    throw new IllegalArgumentException("Conflicting output Java container: " + member);
                }
                container = child;
            }
            if (child != null) {
                path.add(child);
            }
        }
        return path;
    }

    private static String property(String setter) {
        String suffix = setter.substring(3);
        if (suffix.length() > 1 && Character.isUpperCase(suffix.charAt(0))
                && Character.isUpperCase(suffix.charAt(1))) {
            return suffix;
        }
        return Character.toLowerCase(suffix.charAt(0)) + suffix.substring(1);
    }

    private String render(Program program, String packageName, String mapperName, String inputType, boolean environment) {
        source.append("package ").append(packageName).append(";\n\n")
                .append("@org.mapstruct.Mapper\n")
                .append("public abstract class ").append(mapperName).append(" {\n\n")
                .append("    public final ").append(output.javaType).append(" map(")
                .append(inputType).append(" input")
                .append(environment ? ", java.util.Map<java.lang.String, java.lang.String> environment" : "")
                .append(lookupMethods.isEmpty() ? "" : ", " + lookups.repositoryType() + " lookups")
                .append(") {\n")
                .append("        java.util.Objects.requireNonNull(input, \"input\");\n")
                .append("        var state = new ").append(stateType).append("();\n");

        workspace = usesWorkspace(program.statements());
        if (workspace) {
            if (mapperName.equals("WorkEnvironment")) {
                throw new IllegalArgumentException("Mapper name conflicts with generated WorkEnvironment class");
            }
            source.append("        var workEnvironment = new WorkEnvironment(")
                    .append(environment ? "environment" : "null").append(");\n");
        }
        if (!lookupMethods.isEmpty()) {
            source.append("        java.util.Objects.requireNonNull(lookups, \"lookups\");\n");
        }
        statements(program.statements(), "        ");
        source.append("        return create0(state);\n")
                .append("    }\n\n")
                .append("    private static boolean sqlEquals(java.lang.String left, java.lang.String right) {\n")
                .append("        return left != null && left.equals(right);\n")
                .append("    }\n\n");

        if (workspace) {
            EsqlEnvironmentJava.appendTo(source);
        }
        lookups.hooks().forEach(this::renderLookup);
        for (int i = 0; i < inputs.size(); i++) {
            renderRead(i, inputType, inputs.get(i));
        }
        renderContainer(output);
        source.append("    protected static final class ").append(stateType).append(" {\n");
        for (int i = 0; i < writes.size(); i++) {
            source.append("        public java.lang.String value").append(i).append(";\n");
        }
        containers.values().stream().flatMap(List::stream).distinct()
                .filter(container -> container.tracksPresence)
                .forEach(container -> source.append("        private boolean present")
                        .append(container.index).append(";\n"));
        return source.append("    }\n}\n").toString();
    }

    private void renderLookup(EsqlLookupPlan.Hook hook) {
        source.append("    private static java.lang.String ").append(hook.method()).append('(')
                .append(lookups.repositoryType()).append(" lookups");
        var names = new ArrayList<String>();
        for (int i = 0; i < hook.lookup().keys().size(); i++) {
            String name = "key" + (i + 1);
            names.add(name);
            source.append(", java.lang.String ").append(name);
        }
        source.append(") {\n")
                .append("        if (")
                .append(String.join(" || ", names.stream().map(name -> name + " == null").toList()))
                .append(") {\n            return null;\n        }\n")
                .append("        return lookups.").append(hook.method()).append('(')
                .append(String.join(", ", names)).append(");\n    }\n\n");
    }

    private void renderRead(int index, String inputType, Field field) {
        source.append("    private static java.lang.String read").append(index)
                .append('(').append(inputType).append(" input) {\n");
        var receiver = "input";
        for (int i = 0; i < field.steps().size(); i++) {
            var getter = field.steps().get(i).getter();
            if (i == field.steps().size() - 1) {
                source.append("        return ").append(receiver).append('.').append(getter).append("();\n");
            } else {
                var variable = "part" + i;
                source.append("        var ").append(variable).append(" = ").append(receiver)
                        .append('.').append(getter).append("();\n")
                        .append("        if (").append(variable).append(" == null) {\n")
                        .append("            return null;\n")
                        .append("        }\n");
                receiver = variable;
            }
        }
        source.append("    }\n\n");
    }

    private void renderContainer(Container container) {
        source.append("    private ").append(container.javaType).append(" create").append(container.index)
                .append('(').append(stateType).append(" state) {\n")
                .append("        var target = new ").append(container.javaType).append("();\n");
        if (!container.leaves.isEmpty()) {
            source.append("        apply").append(container.index).append("(state, target);\n");
        }
        for (var child : container.children.values()) {
            var nonNull = child.presenceChecks();
            source.append("        if (").append(String.join(" || ", nonNull)).append(") {\n")
                    .append("            target.").append(child.step.setter()).append("(create")
                    .append(child.index).append("(state));\n")
                    .append("        }\n");
        }
        source.append("        return target;\n")
                .append("    }\n\n");

        if (!container.leaves.isEmpty()) {
            source.append("    @org.mapstruct.BeanMapping(ignoreByDefault = true)\n");
            for (var entry : container.leaves.entrySet()) {
                source.append("    @org.mapstruct.Mapping(target = \"").append(entry.getKey())
                        .append("\", source = \"state.value").append(entry.getValue().index()).append("\")\n");
            }
            source.append("    protected abstract void apply").append(container.index)
                    .append('(').append(stateType).append(" state, @org.mapstruct.MappingTarget ")
                    .append(container.javaType).append(" target);\n\n");
        }

        container.children.values().forEach(this::renderContainer);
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
                case DeclareString declaration -> {
                    if (characterLocals.containsKey(declaration.symbol())) {
                        throw localError(position, "Duplicate CHARACTER local: " + declaration.symbol());
                    }
                    String initial = expression(declaration.initial(), position);
                    String name = "localCharacter" + characterLocalIndex++;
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
                    source.append(indent).append("if (sqlEquals(")
                            .append(expression(branch.left(), position)).append(", ")
                            .append(expression(branch.right(), position)).append(")) {\n");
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
        source.append(indent).append(output(assign.target(), assign.position())).append(" = ")
                .append(expression(assign.value(), assign.position())).append(";\n");
    }

    private void subtree(XsdSubtreeCopy copy, String indent) {
        var visited = new HashSet<Container>();
        for (var field : copy.fields()) {
            var chain = containers.get(field.target());
            var path = ((Read) field.value()).path();
            var steps = inputs.get(bound(reads, path, field.position())).steps();
            for (int depth = Math.max(1, copy.outputDepth()); depth <= chain.size(); depth++) {
                var node = chain.get(depth - 1);
                if (visited.add(node)) {
                    node.tracksPresence = true;
                    int inputDepth = depth - copy.outputDepth() + copy.inputDepth();
                    source.append(indent).append("state.present").append(node.index).append(" = ")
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
            case Text text -> literal(text.value());
            case NullValue ignored -> "null";
            case Variable variable -> characterLocal(variable.symbol(), position);
            case EnvironmentRead read -> workspace
                    ? "workEnvironment.read(" + arguments(read.path()) + ")"
                    : "environment.get(" + literal(read.key()) + ")";
            case Lookup lookup -> lookupMethods.get(lookup) + "(lookups, "
                    + String.join(", ", lookup.keys().stream()
                            .map(key -> expression(key.value(), lookup.position())).toList()) + ")";
            case Coalesce coalesce -> "java.util.Objects.requireNonNullElse("
                    + expression(coalesce.primary(), position) + ", " + literal(coalesce.fallback().value()) + ")";
            case Read read -> read.path().root() == Root.OUTPUT
                    ? output(read.path(), position)
                    : "read" + bound(reads, read.path(), position) + "(input)";
        };
    }

    private String output(Path path, Position position) {
        return "state.value" + bound(writes, path, position);
    }

    private static int bound(Map<Path, Integer> bindings, Path path, Position position) {
        var index = bindings.get(path);
        if (index == null) {
            throw new IllegalArgumentException(position.line() + ":" + position.column()
                    + ": Unbound " + path.root() + " path: " + path);
        }
        return index;
    }

    private static String literal(String text) {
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
