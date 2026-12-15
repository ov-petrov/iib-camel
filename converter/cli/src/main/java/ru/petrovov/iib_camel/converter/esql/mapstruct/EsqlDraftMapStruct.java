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

    public record Summary(int assignments, int todos) {
    }

    private static final Set<String> SOAP = Set.of("http://schemas.xmlsoap.org/soap/envelope/",
            "http://www.w3.org/2003/05/soap-envelope");

    private static final String STRING = "java.lang.String";
    private static final Map<String, String> BOXED = Map.of(
            "boolean", "java.lang.Boolean", "int", "java.lang.Integer", "long", "java.lang.Long",
            "byte", "java.lang.Byte", "short", "java.lang.Short", "float", "java.lang.Float", "double", "java.lang.Double");

    private final String packageName;
    private final String mapper;
    private final Model input;
    private final Model output;
    private boolean inferredNamespaces;
    private final Map<EsqlMapping.Path, Field> resolved = new LinkedHashMap<>();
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
            int todos = Math.toIntExact(regions.stream().filter(Region::manual).count());
            int assignments = regions.stream().flatMap(region -> region.statements().stream())
                    .mapToInt(EsqlDraftMapStruct::countAssignments).sum();
            var summary = new Summary(assignments, todos);
            Files.writeString(bundle.resolve("draft-report.md"), report(regions, summary, generator.inferredNamespaces));
            Files.writeString(bundle.resolve("mapping.properties"), """
                    draft=true
                    entryPoint=mapDraft
                    inputType=%s
                    outputType=%s
                    mapper=%s.%s
                    """.formatted(sourceDto.javaType(), targetDto.javaType(), packageName, mapper));
            Files.move(bundle, deliver);
            return summary;
        } finally {
            EsqlXsdMapStructCompiler.deleteTree(staging);
        }
    }

    private List<Region> bind(List<Region> regions) {
        var checked = new ArrayList<Region>();
        for (var region : regions) {
            try {
                region.statements().forEach(this::check);
                checked.add(region);
            } catch (UnboundField e) {
                checked.add(region.manual(e.getMessage()));
            }
        }
        return checked;
    }

    private static final class UnboundField extends RuntimeException {
        private UnboundField(String reason) {
            super(reason);
        }
    }

    private void check(Statement statement) {
        switch (statement) {
            case Assign assign -> {
                var target = field(assign.target());
                if (assign.value() instanceof Read read) {
                    var from = field(read.path());
                    if (!valueType(target).equals(valueType(from))) {
                        throw new UnboundField("Convert incompatible source and target scalar types explicitly.");
                    }
                    if (primitive(target) && (!primitive(from) || !from.required())) {
                        throw new UnboundField("Choose a missing-value policy for the primitive target field.");
                    }
                } else {
                    if (!STRING.equals(valueType(target))) {
                        throw new UnboundField("Convert the expression to the target scalar type explicitly.");
                    }
                    checkString(assign.value());
                }
            }
            case Branch branch -> {
                checkString(branch.left());
                checkString(branch.right());
                branch.whenTrue().forEach(this::check);
                branch.whenFalse().forEach(this::check);
            }
            default -> throw new UnboundField("Review this operation before binding the XML fields.");
        }
    }

    private void checkString(Value value) {
        switch (value) {
            case Text ignored -> { }
            case Read read -> {
                if (!STRING.equals(valueType(field(read.path())))) {
                    throw new UnboundField("Only text fields are supported in draft comparisons and COALESCE.");
                }
            }
            case Coalesce coalesce -> checkString(coalesce.primary());
            default -> throw new UnboundField("Review this expression before binding the XML fields.");
        }
    }

    private static boolean primitive(Field field) {
        return BOXED.containsKey(field.steps().getLast().javaType());
    }

    private static String valueType(Field field) {
        var type = field.steps().getLast().javaType();
        return BOXED.getOrDefault(type, type);
    }

    private Field field(EsqlMapping.Path path) {
        return resolved.computeIfAbsent(path, this::resolve);
    }

    private Field resolve(EsqlMapping.Path path) {
        var names = path.segments().stream().map(s -> new QName(s.namespace(), s.name())).toList();
        boolean source = path.root() == Root.INPUT;
        var model = source ? input : output;
        var side = source ? "source" : "target";
        if (source && names.size() >= 4 && matches(names.get(2), model.root())
                && SOAP.contains(names.getFirst().getNamespaceURI())
                && "Envelope".equals(names.getFirst().getLocalPart())
                && names.get(1).equals(new QName(names.getFirst().getNamespaceURI(), "Body"))) {
            names = names.subList(2, names.size());
        }
        var exact = model.fields().get(names);
        if (exact != null) {
            return exact;
        }
        if (names.isEmpty() || !matches(names.getFirst(), model.root())) {
            throw new UnboundField("Check the " + side + " XML root and namespace against --" + side + "-root.");
        }
        List<QName> candidate = null;
        for (var key : model.nodes().keySet()) {
            if (matchesPath(names, key)) {
                if (candidate != null) {
                    throw new UnboundField("Specify an explicit namespace for the ambiguous " + side + " XML path.");
                }
                candidate = key;
            }
        }
        if (candidate == null) {
            throw new UnboundField("Check the " + side + " XML path, spelling, namespaces and XSD accessors.");
        }
        var inferred = model.fields().get(candidate);
        if (inferred == null) {
            throw new UnboundField("Map the " + side + " collection, complex node or unsupported scalar manually.");
        }
        inferredNamespaces = true;
        return inferred;
    }

    private static boolean matchesPath(List<QName> names, List<QName> key) {
        if (names.size() != key.size()) {
            return false;
        }
        for (int i = 0; i < names.size(); i++) {
            if (!matches(names.get(i), key.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(QName requested, QName actual) {
        return requested.getLocalPart().equals(actual.getLocalPart())
                && (requested.getNamespaceURI().isEmpty() || requested.equals(actual));
    }

    static List<List<Region>> phases(List<Region> regions) {
        var result = new ArrayList<List<Region>>();
        int start = 0;
        int remaining = Math.toIntExact(regions.stream().filter(r -> !r.manual()).count());
        boolean mapped = false;
        for (int i = 0; i < regions.size(); i++) {
            var region = regions.get(i);
            if (region.resetOutput() && mapped && remaining > 0) {
                result.add(regions.subList(start, i));
                start = i;
                mapped = false;
            }
            if (!region.manual()) {
                mapped = true;
                remaining--;
            }
        }
        result.add(regions.subList(start, regions.size()));
        return result;
    }

    private String render(List<Region> regions) {
        var source = new StringBuilder("package ").append(packageName).append(";\n\n")
                .append("@org.mapstruct.Mapper\npublic abstract class ").append(mapper).append(" {\n");
        var hooks = new StringBuilder();
        int n = 0;
        int phaseNumber = 0;
        for (var phase : phases(regions)) {
            String name = ++phaseNumber == 1 ? "mapDraft" : "mapDraftPhase" + phaseNumber;
            source.append("    public final ").append(output.javaType()).append(' ').append(name).append('(')
                    .append(input.javaType()).append(" input) {\n")
                    .append("        java.util.Objects.requireNonNull(input, \"input\");\n")
                    .append("        var target = new ").append(output.javaType()).append("();\n");
            for (var region : phase) {
                if (region.manual()) {
                    emitHook(region, ++n, source, hooks);
                } else {
                    statements(region.statements(), source, "        ");
                }
            }
            source.append("        return target;\n    }\n");
        }
        source.append(hooks);
        readers.forEach((field, method) -> reader(field, method, source));
        writers.forEach((field, method) -> writer(field, method, source));
        return source.append("}\n").toString();
    }

    private void emitHook(Region region, int n, StringBuilder source, StringBuilder hooks) {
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
        if (region.continuation()) {
            source.append("        if (!continueAfter").append(n).append("(input, target)) {\n")
                    .append("            return target;\n        }\n");
            hooks.append("\n    protected boolean continueAfter").append(n).append('(')
                    .append(input.javaType()).append(" input, ").append(output.javaType()).append(" current) {\n")
                    .append("        // TODO ESQL ").append(region.location()).append(" [")
                    .append(region.construct()).append("]: Return false if the original branch exits here.\n")
                    .append("        return true;\n    }\n");
        }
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
        source.append("\n    private static ").append(valueType(field)).append(' ').append(name).append('(')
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
                .append(" root, ").append(valueType(field)).append(" value) {\n");
        if (primitive(field)) {
            source.append("        if (value == null) {\n            return;\n        }\n");
        }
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

    private static int countAssignments(Statement statement) {
        return switch (statement) {
            case Assign ignored -> 1;
            case Branch branch -> java.util.stream.Stream.concat(branch.whenTrue().stream(), branch.whenFalse().stream())
                    .mapToInt(EsqlDraftMapStruct::countAssignments).sum();
            default -> 0;
        };
    }

    private static String report(List<Region> regions, Summary summary, boolean inferredNamespaces) {
        var report = new StringBuilder("""
                # Черновой XML-маппер

                Этот результат неполный: TODO не исполняют исходный ESQL. Наличие Java-кода не подтверждает
                выходные пути IIB/ACE и обязательные поля XSD. Не используйте черновик как рабочую миграцию.

                `mapDraft` применяет перенесённые участки и вызывает TODO по порядку. TODO может изменить текущий DTO
                или вернуть замену. Пока метод возвращает null, текущий DTO остаётся прежним.

                """);
        report.append("Перенесено присваиваний XML: **").append(summary.assignments())
                .append("**. Участков с TODO: **").append(summary.todos()).append("**.\n\n");
        if (summary.assignments() == 0) {
            report.append("**Ни одного присваивания XML не перенесено.** Причины перечислены ниже.\n\n");
        }
        if (inferredNamespaces) {
            report.append("Некоторые пути без явно указанного пространства имён привязаны к единственному совпадению в XSD. ")
                    .append("Сверьте эти пространства имён с реальным XML.\n\n");
        }
        var outputPhases = phases(regions);
        int n = 0;
        for (int i = 0; i < outputPhases.size(); i++) {
            if (outputPhases.size() > 1) {
                String entryPoint = i == 0 ? "mapDraft" : "mapDraftPhase" + (i + 1);
                report.append("\n## `").append(entryPoint).append("`\n\n");
            }
            for (var region : outputPhases.get(i)) {
                report.append("- ").append(region.location()).append(" · ").append(region.construct()).append(" · ");
                if (region.manual()) {
                    report.append("`todo").append(++n).append("`: ").append(region.todo());
                    if (region.continuation()) {
                        report.append(" Условие продолжения: `continueAfter").append(n).append("`.");
                    }
                } else {
                    report.append("перенесено в черновик");
                }
                report.append('\n');
            }
        }
        return report.toString();
    }
}
