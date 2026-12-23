package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Field;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Step;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlEnvironmentJava.stringLiteral;

final class EsqlFieldMappings {

    final EsqlStringJava strings = new EsqlStringJava();
    private final String inputType;
    private final Function<Path, Field> binding;
    private final Set<String> names;
    private final StringBuilder methods = new StringBuilder();

    EsqlFieldMappings(String inputType, Function<Path, Field> binding) {
        this(inputType, binding, new HashSet<>());
    }

    private EsqlFieldMappings(String inputType, Function<Path, Field> binding, Set<String> names) {
        this.inputType = inputType;
        this.binding = binding;
        this.names = names;
    }

    static String target(Field field) {
        return field.steps().stream().map(step -> property(step.setter())).collect(Collectors.joining("."));
    }

    private static String source(Field field) {
        return field.steps().stream().map(step -> property(step.getter())).collect(Collectors.joining("."));
    }

    static String property(String accessor) {
        return java.beans.Introspector.decapitalize(accessor.substring(accessor.startsWith("is") ? 2 : 3));
    }

    String uniqueName(String prefix, Field field) {
        var base = new StringBuilder(prefix);
        for (var step : field.steps()) {
            base.append(step.setter().substring(3));
        }
        String name = base.toString();
        for (int i = 2; !names.add(name); i++) {
            name = base + Integer.toString(i);
        }
        return name;
    }

    Map<Field, List<Statement>> group(List<Statement> statements) {
        var groups = new LinkedHashMap<Field, List<Statement>>();
        for (var statement : statements) {
            if (statement instanceof Assign assign) {
                groups.computeIfAbsent(binding.apply(assign.target()), key -> new ArrayList<>()).add(assign);
            } else if (statement instanceof Branch branch) {
                var yes = group(branch.whenTrue());
                var no = group(branch.whenFalse());
                var targets = new LinkedHashSet<>(yes.keySet());
                targets.addAll(no.keySet());
                for (var field : targets) {
                    var rule = new Branch(branch.position(), branch.condition(),
                        yes.getOrDefault(field, List.of()), no.getOrDefault(field, List.of()));
                    groups.computeIfAbsent(field, key -> new ArrayList<>()).add(rule);
                }
            } else {
                throw new IllegalArgumentException("Expected a field assignment or conditional");
            }
        }
        return groups;
    }

    boolean nullableParent(List<Statement> rules) {
        return rules.getLast() instanceof Assign assign && assign.value() instanceof Read read
                && !requiredParents(binding.apply(read.path()));
    }

    private void append(StringBuilder out, Field target, List<Statement> rules, boolean multipleSources,
                        boolean preserveParents, boolean allowConstant) {
        String prefix = multipleSources ? "input." : "";
        out.append("    @Mapping(target = ").append(stringLiteral(target(target))).append(", ");
        if (rules.getLast() instanceof Assign assign && assign.value() instanceof Read read) {
            out.append("source = ").append(stringLiteral(prefix + source(binding.apply(read.path()))));
        } else if (allowConstant && rules.getLast() instanceof Assign assign && assign.value() instanceof Text text
            && !text.value().isEmpty() && text.value().chars()
            .noneMatch(c -> c == '\\' || c == '"' || Character.isISOControl(c))) {
            out.append("constant = ").append(stringLiteral(text.value()));
        } else {
            var inputs = new LinkedHashSet<Field>();
            collectInputs(rules.getLast() instanceof Assign last ? List.of(last) : rules, inputs);
            Field scalar = inputs.size() == 1 && requiredParents(inputs.getFirst()) ? inputs.getFirst() : null;
            String name = uniqueName("map", target);
            String from = scalar == null ? (multipleSources ? "input" : ".") : prefix + source(scalar);
            out.append("source = ").append(stringLiteral(from))
                .append(", qualifiedByName = ").append(stringLiteral(name));
            namedMethod(name, target, rules, scalar, inputs);
        }
        if (preserveParents) {
            out.append(", nullValuePropertyMappingStrategy = org.mapstruct.NullValuePropertyMappingStrategy.SET_TO_NULL");
        }
        out.append(")\n");
    }

    void appendGrouped(StringBuilder out, Map<Field, List<Statement>> groups, boolean multipleSources,
                       boolean updating, boolean preserveParents) {
        var candidates = new LinkedHashMap<Step, List<Field>>();
        for (var field : groups.keySet()) {
            candidates.computeIfAbsent(field.steps().getFirst(), ignored -> new ArrayList<>()).add(field);
        }
        for (var fields : candidates.values()) {
            if (multipleSources || !appendNested(out, fields, groups, updating)) {
                boolean allowConstant = fields.stream().noneMatch(field ->
                        field.steps().size() > 1 && nullableParent(groups.get(field)));
                fields.forEach(field -> append(out, field, groups.get(field), multipleSources,
                        preserveParents, allowConstant));
            }
        }
    }

    private boolean appendNested(StringBuilder out, List<Field> fields, Map<Field, List<Statement>> rules,
                                 boolean updating) {
        var targetParent = fields.getFirst().steps().getFirst();
        Step sourceParent = null;
        var relativeSources = new LinkedHashMap<Path, Field>();
        var relativeTargets = new LinkedHashMap<Field, List<Statement>>();
        for (var field : fields) {
            var group = rules.get(field);
            if (field.steps().size() < 2 || group.size() != 1 || !(group.getFirst() instanceof Assign assign)
                    || !(assign.value() instanceof Read read)) {
                return false;
            }
            var from = binding.apply(read.path());
            if (from.steps().size() < 2 || (sourceParent != null && !sourceParent.equals(from.steps().getFirst()))) {
                return false;
            }
            sourceParent = from.steps().getFirst();
            relativeSources.put(read.path(), relative(from));
            relativeTargets.put(relative(field), group);
        }
        String name = uniqueName("map", new Field(List.of(targetParent), targetParent.required()));
        out.append("    @Mapping(target = ").append(stringLiteral(property(targetParent.setter())))
                .append(", source = ").append(stringLiteral(property(sourceParent.getter())))
                .append(", qualifiedByName = ").append(stringLiteral(name));
        if (updating) {
            out.append(", nullValuePropertyMappingStrategy = org.mapstruct.NullValuePropertyMappingStrategy.IGNORE");
        }
        out.append(")\n");
        var nested = new EsqlFieldMappings(sourceParent.javaType(), relativeSources::get, names);
        methods.append("\n    @Named(").append(stringLiteral(name)).append(")\n")
                .append("    @BeanMapping(ignoreByDefault = true)\n");
        nested.appendGrouped(methods, relativeTargets, false, updating, false);
        methods.append("    protected abstract ");
        if (updating) {
            methods.append("void ").append(name).append('(').append(sourceParent.javaType())
                    .append(" input, @MappingTarget ").append(targetParent.javaType()).append(" target);\n");
        } else {
            methods.append(targetParent.javaType()).append(' ').append(name).append('(')
                    .append(sourceParent.javaType()).append(" input);\n");
        }
        methods.append(nested.methods());
        return true;
    }

    private static Field relative(Field field) {
        var steps = field.steps().subList(1, field.steps().size());
        return new Field(steps, steps.stream().allMatch(Step::required));
    }

    private void collectInputs(List<Statement> statements, Set<Field> inputs) {
        for (var statement : statements) {
            if (statement instanceof Assign assign) {
                collectInput(assign.value(), inputs);
            } else if (statement instanceof Branch branch) {
                collectInput(branch.condition(), inputs);
                collectInputs(branch.whenTrue(), inputs);
                collectInputs(branch.whenFalse(), inputs);
            }
        }
    }

    private void collectInput(Value value, Set<Field> inputs) {
        if (value instanceof Read read) {
            inputs.add(binding.apply(read.path()));
        } else if (value instanceof EsqlMapping.Operation operation) {
            operation.arguments().forEach(argument -> collectInput(argument, inputs));
        } else if (value instanceof Coalesce coalesce) {
            coalesce.arguments().forEach(argument -> collectInput(argument, inputs));
        }
    }

    static boolean requiredParents(Field field) {
        return field.steps().subList(0, field.steps().size() - 1).stream().allMatch(Step::required);
    }

    private void namedMethod(String name, Field target, List<Statement> rules, Field scalar, Set<Field> inputs) {
        var type = target.steps().getLast().javaType();
        methods.append("\n    @Named(").append(stringLiteral(name)).append(")\n")
            .append("    protected ").append(type).append(' ').append(name).append('(')
            .append(scalar == null ? inputType + " input" : scalar.steps().getLast().javaType() + " value")
            .append(") {\n");
        if (rules.getLast() instanceof Assign assign && assign.value() instanceof Coalesce coalesce) {
            appendCoalesce(coalesce, scalar);
        } else if (rules.getLast() instanceof Assign assign && assign.value() instanceof Operation choice
                && choice.op() == Op.CHOICE) {
            var locals = new HashMap<Field, String>();
            if (scalar == null) {
                for (var field : inputs) {
                    var variable = uniqueName("input", field);
                    locals.put(field, variable);
                    methods.append("        var ").append(variable).append(" = ").append(readInput(field)).append(";\n");
                }
            }
            appendReturn(choice, field -> scalar == null ? locals.get(field) : "value", "        ");
        } else if (rules.getLast() instanceof Assign assign) {
            methods.append("        return ").append(expression(assign.value(), scalar)).append(";\n");
        } else if (rules.size() == 1 && rules.getFirst() instanceof Branch branch
            && singleAssignment(branch.whenTrue()) && singleAssignment(branch.whenFalse())) {
            methods.append("        if (").append(condition(branch, scalar)).append(") {\n")
                .append("            return ").append(expression(((Assign) branch.whenTrue().getFirst()).value(), scalar))
                .append(";\n        }\n")
                .append("        return ").append(expression(((Assign) branch.whenFalse().getFirst()).value(), scalar))
                .append(";\n");
        } else {
            methods.append("        ").append(type).append(" result = null;\n");
            emitRules(rules, scalar, "        ");
            methods.append("        return result;\n");
        }
        methods.append("    }\n");
    }

    private void appendReturn(Value value, Function<Field, String> read, String indent) {
        if (value instanceof Operation choice && choice.op() == Op.CHOICE) {
            var args = choice.arguments();
            methods.append(indent).append("if (").append(render(args.getFirst(), read)).append(") {\n");
            appendReturn(args.get(1), read, indent + "    ");
            methods.append(indent).append("}\n");
            appendReturn(args.get(2), read, indent);
        } else {
            methods.append(indent).append("return ").append(render(value, read)).append(";\n");
        }
    }

    private void appendCoalesce(Coalesce coalesce, Field scalar) {
        var arguments = coalesce.arguments();
        for (int i = 0; i < arguments.size(); i++) {
            var argument = arguments.get(i);
            String value = expression(argument, scalar);
            if (i == arguments.size() - 1 || argument instanceof Text) {
                methods.append("        return ").append(value).append(";\n");
                return;
            }
            String local = "candidate" + (i + 1);
            methods.append("        var ").append(local).append(" = ").append(value).append(";\n")
                .append("        if (").append(local).append(" != null) {\n")
                .append("            return ").append(local).append(";\n        }\n");
        }
    }

    static String coalesce(Coalesce coalesce, Function<Value, String> render) {
        return coalesce(coalesce.arguments().stream().map(render).toList(),
            coalesce.arguments().getLast() instanceof Text);
    }

    static String coalesce(List<String> arguments, boolean literalFallback) {
        String fallback = arguments.getLast();
        for (int i = arguments.size() - 2; i >= 0; i--) {
            String primary = arguments.get(i);
            if (i == arguments.size() - 2 && literalFallback) {
                fallback = "java.util.Objects.requireNonNullElse(" + primary + ", " + fallback + ")";
            } else {
                fallback = "switch (" + primary + ") { case null -> " + fallback
                    + "; case java.lang.String present -> present; }";
            }
        }
        return fallback;
    }

    private static boolean singleAssignment(List<Statement> rules) {
        return rules.size() == 1 && rules.getFirst() instanceof Assign;
    }

    private void emitRules(List<Statement> rules, Field scalar, String indent) {
        for (var rule : rules) {
            if (rule instanceof Assign assign) {
                methods.append(indent).append("result = ").append(expression(assign.value(), scalar)).append(";\n");
            } else if (rule instanceof Branch branch) {
                methods.append(indent).append("if (").append(condition(branch, scalar)).append(") {\n");
                emitRules(branch.whenTrue(), scalar, indent + "    ");
                if (!branch.whenFalse().isEmpty()) {
                    methods.append(indent).append("} else {\n");
                    emitRules(branch.whenFalse(), scalar, indent + "    ");
                }
                methods.append(indent).append("}\n");
            }
        }
    }

    String condition(Branch branch, Field scalar) {
        return expression(branch.condition(), scalar);
    }

    private String expression(Value value, Field scalar) {
        return render(value, field -> scalar == null ? readInput(field) : "value");
    }

    private String render(Value value, Function<Field, String> readField) {
        return switch (value) {
            case EsqlMapping.Operation operation -> strings.render(operation, argument -> render(argument, readField));
            case EsqlMapping.NullValue ignored -> "(java.lang.String) null";
            case Text text -> stringLiteral(text.value());
            case Read read -> readField.apply(binding.apply(read.path()));
            case Coalesce coalesce -> coalesce(coalesce, argument -> render(argument, readField));
            default -> throw new IllegalArgumentException("Expected a field expression");
        };
    }

    static String readInput(Field field) {
        if (field.steps().size() == 1) {
            return "input." + field.steps().getFirst().getter() + "()";
        }
        var result = new StringBuilder("java.util.Optional.ofNullable(input.")
                .append(field.steps().getFirst().getter()).append("())");
        for (var step : field.steps().subList(1, field.steps().size())) {
            result.append(".map(node -> node.").append(step.getter()).append("())");
        }
        return result.append(".orElse(null)").toString();
    }

    String mapper(String packageName, String mapperName, StringBuilder body) {
        var header = new StringBuilder("package ").append(packageName).append(";\n\n");
        String code = "@Mapper\npublic abstract class " + mapperName + " {\n\n" + body + "}\n";
        for (String annotation : List.of("BeanMapping", "Mapper", "Mapping", "MappingTarget", "Named")) {
            if (mapperName.equals(annotation)) {
                code = code.replaceAll("(?m)^( *)@" + annotation + "\\b", "$1@org.mapstruct." + annotation);
            } else if (code.contains("@" + annotation)) {
                header.append("import org.mapstruct.").append(annotation).append(";\n");
            }
        }
        return header.append('\n').append(code).toString();
    }

    String methods() {
        return methods.toString() + strings.usedHelpers();
    }
}
