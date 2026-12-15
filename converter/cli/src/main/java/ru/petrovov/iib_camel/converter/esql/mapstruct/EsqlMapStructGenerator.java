package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;

public final class EsqlMapStructGenerator {

    private final EsqlMapStructBindings bindings;
    private final StringBuilder source = new StringBuilder();

    private EsqlMapStructGenerator(EsqlMapStructBindings bindings) {
        this.bindings = bindings;
    }

    public static String generate(Program program, EsqlMapStructBindings bindings) {
        return new EsqlMapStructGenerator(bindings).render(program);
    }

    private String render(Program program) {
        var properties = bindings.outputProperties().values().stream().sorted().toList();
        var stateType = bindings.mapperName() + "State";
        source.append("package ").append(bindings.packageName()).append(";\n\n")
                .append("@org.mapstruct.Mapper(unmappedTargetPolicy = org.mapstruct.ReportingPolicy.ERROR)\n")
                .append("public abstract class ").append(bindings.mapperName()).append(" {\n\n")
                .append("    public final ").append(bindings.outputType()).append(" map(")
                .append(bindings.inputType()).append(" input) {\n")
                .append("        java.util.Objects.requireNonNull(input, \"input\");\n")
                .append("        var state = new ").append(stateType).append("();\n");

        statements(program.statements(), "        ");
        source.append("        return materialize(state);\n")
                .append("    }\n\n")
                .append("    private static boolean sqlEquals(java.lang.String left, java.lang.String right) {\n")
                .append("        return left != null && left.equals(right);\n")
                .append("    }\n\n");

        for (String property : properties) {
            source.append("    @org.mapstruct.Mapping(target = \"").append(property)
                    .append("\", source = \"state.").append(property).append("\")\n");
        }
        source.append("    protected abstract ").append(bindings.outputType())
                .append(" materialize(").append(stateType).append(" state);\n\n")
                .append("    protected static final class ").append(stateType).append(" {\n");
        for (String property : properties) {
            source.append("        public java.lang.String ").append(property).append(";\n");
        }
        return source.append("    }\n}\n").toString();
    }

    private void statements(List<Statement> statements, String indent) {
        for (Statement statement : statements) {
            var position = statement.position();
            switch (statement) {
                case EsqlMapping.DeclareString declaration ->
                        throw error(position, "CHARACTER requires XSD split-flow mode");
                case EsqlMapping.AssignString assign ->
                        throw error(position, "CHARACTER requires XSD split-flow mode");
                case EsqlMapping.EnvironmentBind bind -> throw error(position, "Environment requires XSD split-flow mode");
                case EsqlMapping.EnvironmentCreate create -> throw error(position, "Environment requires XSD split-flow mode");
                case EsqlMapping.EnvironmentAssign set -> throw error(position, "Environment requires XSD split-flow mode");
                case Assign assign -> source.append(indent)
                        .append(output(assign.target(), position)).append(" = ")
                        .append(expression(assign.value(), position)).append(";\n");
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
    }

    private String expression(Value value, Position position) {
        return switch (value) {
            case Text text -> literal(text.value());
            case Read read -> read.path().root() == Root.OUTPUT
                    ? output(read.path(), position)
                    : "input." + binding(read.path(), position) + "()";
            default -> throw new IllegalArgumentException("Value requires XSD split-flow mode");
        };
    }

    private String output(Path path, Position position) {
        if (path.root() != Root.OUTPUT) {
            throw error(position, "Expected output path: " + path);
        }
        return "state." + binding(path, position);
    }

    private String binding(Path path, Position position) {
        var lookup = path.root() == Root.INPUT ? bindings.inputAccessors() : bindings.outputProperties();
        String name = lookup.get(path);
        if (name == null) {
            throw error(position, "Unbound " + path.root() + " path: " + path);
        }
        return name;
    }

    private static IllegalArgumentException error(Position position, String reason) {
        return new IllegalArgumentException(position.line() + ":" + position.column() + ": " + reason);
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
                    } else {
                        result.append(c);
                    }
                }
            }
        }
        return result.append('"').toString();
    }
}
