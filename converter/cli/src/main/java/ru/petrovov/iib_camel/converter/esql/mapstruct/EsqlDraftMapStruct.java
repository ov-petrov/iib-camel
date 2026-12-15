package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.SourceVersion;
import javax.xml.namespace.QName;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlDraftPlanner.Region;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Field;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;

public final class EsqlDraftMapStruct {

    public record Summary(int automaticRegions, int todos) {
    }

    private static final Set<String> SOAP = Set.of("http://schemas.xmlsoap.org/soap/envelope/",
            "http://www.w3.org/2003/05/soap-envelope");

    private final String packageName;
    private final String mapper;
    private final Model input;
    private final Model output;
    private final Map<Field, String> readers = new LinkedHashMap<>();
    private final Map<Field, String> writers = new LinkedHashMap<>();

    private EsqlDraftMapStruct(String packageName, String mapper, Model input, Model output) {
        this.packageName = packageName;
        this.mapper = mapper;
        this.input = input;
        this.output = output;
    }

    public static Summary generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                   QName targetRoot, String packageName, String requestedMapper, Path destination,
                                   PrintWriter diagnostics) throws Exception {
        if (!SourceVersion.isName(packageName, SourceVersion.RELEASE_21)
                || !SourceVersion.isIdentifier(requestedMapper) || SourceVersion.isKeyword(requestedMapper)) {
            throw new IllegalArgumentException("Invalid package or mapper name");
        }
        String mapper = requestedMapper.endsWith("Draft") ? requestedMapper : requestedMapper + "Draft";
        var deliver = destination.toAbsolutePath().normalize();
        if (deliver.getParent() == null || Files.exists(deliver, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Output directory must not already exist: " + deliver);
        }
        var staging = Files.createTempDirectory(Files.createDirectories(deliver.getParent()), ".esql-draft-");
        try {
            var inputSources = staging.resolve("input");
            var outputSources = staging.resolve("output");
            var sourceDto = XsdDtoModel.generateDraft(sourceSchema, sourceRoot, packageName + ".source", inputSources,
                    diagnostics);
            var targetDto = XsdDtoModel.generateDraft(targetSchema, targetRoot, packageName + ".target", outputSources,
                    diagnostics);
            var generator = new EsqlDraftMapStruct(packageName, mapper, sourceDto, targetDto);
            var regions = generator.bind(EsqlDraftPlanner.plan(esql));
            String java = generator.render(regions);
            var bundle = Files.createDirectory(staging.resolve("bundle"));
            EsqlXsdMapStructCompiler.copySources(inputSources, bundle);
            EsqlXsdMapStructCompiler.copySources(outputSources, bundle);
            var mapperDirectory = Files.createDirectories(bundle.resolve(packageName.replace('.', '/')));
            Files.writeString(mapperDirectory.resolve(mapper + ".java"), java);
            Files.writeString(bundle.resolve("draft-report.md"), report(regions));
            Files.writeString(bundle.resolve("mapping.properties"), """
                    draft=true
                    entryPoint=mapDraft
                    inputType=%s
                    outputType=%s
                    mapper=%s.%s
                    """.formatted(sourceDto.javaType(), targetDto.javaType(), packageName, mapper));
            Files.move(bundle, deliver);
            int todos = Math.toIntExact(regions.stream().filter(Region::manual).count());
            return new Summary(regions.size() - todos, todos);
        } finally {
            EsqlXsdMapStructCompiler.deleteTree(staging);
        }
    }

    private List<Region> bind(List<Region> regions) {
        var checked = new ArrayList<Region>();
        for (var region : regions) {
            checked.add(region.manual() || region.statements().stream().allMatch(this::bound)
                    ? region : region.manual("Bind the original field paths to the XSD DTOs; a scalar path did not bind."));
        }
        return checked;
    }

    private boolean bound(Statement statement) {
        return switch (statement) {
            case Assign assign -> field(assign.target()) != null && bound(assign.value());
            case Branch branch -> bound(branch.left()) && bound(branch.right())
                    && branch.whenTrue().stream().allMatch(this::bound)
                    && branch.whenFalse().stream().allMatch(this::bound);
            default -> false;
        };
    }

    private boolean bound(Value value) {
        return switch (value) {
            case Read read -> field(read.path()) != null;
            case Coalesce coalesce -> bound(coalesce.primary());
            case Text ignored -> true;
            default -> false;
        };
    }

    private Field field(EsqlMapping.Path path) {
        var names = path.segments().stream().map(s -> new QName(s.namespace(), s.name())).toList();
        if (path.root() == Root.OUTPUT) {
            return output.fields().get(names);
        }
        if (names.size() >= 4 && names.get(2).equals(input.root())
                && SOAP.contains(names.getFirst().getNamespaceURI())
                && "Envelope".equals(names.getFirst().getLocalPart())
                && names.get(1).equals(new QName(names.getFirst().getNamespaceURI(), "Body"))) {
            names = names.subList(2, names.size());
        }
        return input.fields().get(names);
    }

    private String render(List<Region> regions) {
        var source = new StringBuilder("package ").append(packageName).append(";\n\n")
                .append("@org.mapstruct.Mapper\npublic abstract class ").append(mapper).append(" {\n")
                .append("    public final ").append(output.javaType()).append(" mapDraft(").append(input.javaType())
                .append(" input) {\n")
                .append("        java.util.Objects.requireNonNull(input, \"input\");\n")
                .append("        var target = new ").append(output.javaType()).append("();\n");
        var hooks = new StringBuilder();
        int n = 0;
        for (var region : regions) {
            if (region.manual()) {
                n++;
                source.append("        var replacement").append(n).append(" = todo").append(n)
                        .append("(input, target);\n")
                        .append("        if (replacement").append(n).append(" != null) {\n")
                        .append("            target = replacement").append(n).append(";\n")
                        .append("        }\n");
                hooks.append("\n    protected ").append(output.javaType()).append(" todo").append(n).append('(')
                        .append(input.javaType()).append(" input, ").append(output.javaType()).append(" current) {\n")
                        .append("        // TODO ESQL ").append(region.location()).append(" [")
                        .append(region.construct()).append("]: ").append(region.todo()).append('\n')
                        .append("        return null;\n    }\n");
            } else {
                statements(region.statements(), source, "        ");
            }
        }
        source.append("        return target;\n    }\n").append(hooks);
        readers.forEach((field, method) -> reader(field, method, source));
        writers.forEach((field, method) -> writer(field, method, source));
        return source.append("}\n").toString();
    }

    private void statements(List<Statement> statements, StringBuilder source, String indent) {
        for (var statement : statements) {
            switch (statement) {
                case Assign assign -> {
                    var field = field(assign.target());
                    String method = writers.computeIfAbsent(field, ignored -> "write" + writers.size());
                    source.append(indent).append(method).append("(target, ").append(expression(assign.value()))
                            .append(");\n");
                }
                case Branch branch -> {
                    source.append(indent).append("if (java.util.Optional.ofNullable(")
                            .append(expression(branch.left())).append(").filter(value -> value.equals(")
                            .append(expression(branch.right())).append(")).isPresent()) {\n");
                    statements(branch.whenTrue(), source, indent + "    ");
                    if (!branch.whenFalse().isEmpty()) {
                        source.append(indent).append("} else {\n");
                        statements(branch.whenFalse(), source, indent + "    ");
                    }
                    source.append(indent).append("}\n");
                }
                default -> throw new IllegalStateException("Non-draft statement");
            }
        }
    }

    private String expression(Value value) {
        return switch (value) {
            case Text text -> EsqlEnvironmentJava.stringLiteral(text.value());
            case Read read -> readers.computeIfAbsent(field(read.path()), ignored -> "read" + readers.size())
                    + "(input)";
            case Coalesce coalesce -> "java.util.Objects.requireNonNullElse(" + expression(coalesce.primary())
                    + ", " + expression(coalesce.fallback()) + ")";
            default -> throw new IllegalStateException("Non-draft expression");
        };
    }

    private void reader(Field field, String name, StringBuilder source) {
        source.append("\n    private static java.lang.String ").append(name).append('(')
                .append(input.javaType()).append(" root) {\n");
        String parent = "root";
        for (int i = 0; i < field.steps().size() - 1; i++) {
            var step = field.steps().get(i);
            String current = "node" + i;
            source.append("        var ").append(current).append(" = ").append(parent).append('.')
                    .append(step.getter()).append("();\n        if (").append(current).append(" == null) {\n")
                    .append("            return null;\n        }\n");
            parent = current;
        }
        source.append("        return ").append(parent).append('.').append(field.steps().getLast().getter())
                .append("();\n    }\n");
    }

    private void writer(Field field, String name, StringBuilder source) {
        source.append("\n    private static void ").append(name).append('(').append(output.javaType())
                .append(" root, java.lang.String value) {\n");
        String parent = "root";
        for (int i = 0; i < field.steps().size() - 1; i++) {
            var step = field.steps().get(i);
            String current = "node" + i;
            source.append("        var ").append(current).append(" = ").append(parent).append('.')
                    .append(step.getter()).append("();\n        if (").append(current).append(" == null) {\n")
                    .append("            if (value == null) {\n                return;\n            }\n")
                    .append("            ").append(current).append(" = new ").append(step.javaType())
                    .append("();\n            ").append(parent).append('.').append(step.setter()).append('(')
                    .append(current).append(");\n        }\n");
            parent = current;
        }
        source.append("        ").append(parent).append('.').append(field.steps().getLast().setter())
                .append("(value);\n    }\n");
    }

    private static String report(List<Region> regions) {
        var report = new StringBuilder("""
                # Черновой XML-маппер

                Этот результат неполный: TODO не исполняют исходный ESQL. Наличие Java-кода не подтверждает
                выходные пути IIB/ACE и обязательные поля XSD. Не используйте черновик как рабочую миграцию.

                `mapDraft` применяет перенесённые участки и вызывает TODO по порядку. TODO может изменить текущий DTO
                или вернуть замену. Пока метод возвращает null, текущий DTO остаётся прежним.

                """);
        int n = 0;
        for (var region : regions) {
            report.append("- ").append(region.location()).append(" · ").append(region.construct()).append(" · ");
            if (region.manual()) {
                report.append("`todo").append(++n).append("`: ").append(region.todo());
            } else {
                report.append("перенесено в черновик");
            }
            report.append('\n');
        }
        return report.toString();
    }
}
