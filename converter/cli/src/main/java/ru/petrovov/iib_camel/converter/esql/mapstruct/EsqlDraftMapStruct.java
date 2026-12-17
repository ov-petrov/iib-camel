package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlDraftPlanner.Region;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Field;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;

import javax.lang.model.SourceVersion;
import javax.xml.namespace.QName;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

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
    private final EsqlFieldMappings mappings;
    private final EsqlDtoImports imports;
    private final StringBuilder mappingMethods = new StringBuilder();
    private int blockNumber;

    private EsqlDraftMapStruct(String packageName, String mapper, Model input, Model output) {
        this.packageName = packageName;
        this.mapper = mapper;
        this.input = input;
        this.output = output;
        imports = new EsqlDtoImports(packageName, mapper, input.javaType(), output.javaType());
        mappings = new EsqlFieldMappings(input.javaType(), path -> EsqlXsdMapStructGenerator.Field.from(field(path)),
                imports);
    }

    public static Summary generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                   QName targetRoot, String packageName, String requestedMapper, Path destination,
                                   PrintWriter diagnostics, Path fixturesDirectory) throws Exception {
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
                    diagnostics, sourceDto);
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
            generator.writeTests(bundle, regions, fixturesDirectory);
            Files.move(bundle, deliver);
            return summary;
        } finally {
            EsqlXsdMapStructCompiler.deleteTree(staging);
        }
    }

    private void writeTests(Path bundle, List<Region> regions, Path fixturesDirectory) throws IOException {
        var plans = new LinkedHashMap<String, EsqlMapperTestOracle.Plan>();
        var phases = phases(regions);
        for (int i = 0; i < phases.size(); i++) {
            plans.put(i == 0 ? "mapDraft" : "mapDraftPhase" + (i + 1),
                    EsqlMapperTestOracle.plan(phases.get(i), this::field));
        }
        var fixtures = readFixtures(fixturesDirectory);
        EsqlMapperTestGenerator.write(bundle, packageName, mapper, input, output, plans, fixtures);
        var tests = Files.createDirectories(bundle.resolve("tests"));
        try (var template = EsqlDraftMapStruct.class.getResourceAsStream("/esql-mapstruct-test-pom.xml")) {
            if (template == null) {
                throw new IOException("Missing Maven template for generated mapper tests");
            }
            Files.copy(template, tests.resolve("pom.xml"));
        }
        var coverage = new StringBuilder("""
                # Покрытие сгенерированных тестов

                Тесты запускают скомпилированный MapStruct-маппер. Автоматические ожидаемые значения
                вычислены из поддерживаемого подмножества ESQL, а не из Java-маппера. Операции TODO,
                непроверенные поля и полное соответствие IIB или XSD эти тесты не подтверждают.
                Пользовательские XML-сценарии сравнивают полное дерево для входного метода `mapDraft`.

                """);
        coverage.append("Сценариев с заданным ожидаемым XML: **").append(fixtures.size()).append("**.\n");
        for (var item : plans.entrySet()) {
            var plan = item.getValue();
            var checked = new HashSet<Field>();
            plan.samples().forEach(sample -> checked.addAll(sample.expected().keySet()));
            coverage.append("\n## `").append(item.getKey()).append("`\n\n")
                    .append("Автоматических сценариев: **").append(plan.samples().size()).append("**. ")
                    .append("Проверенных скалярных полей: **").append(checked.size()).append(" из ")
                    .append(output.fields().size()).append(" распознанных по XSD**.\n");
            if (plan.samples().isEmpty() && (fixtures.isEmpty() || !item.getKey().equals("mapDraft"))) {
                coverage.append("Для этой фазы нет исполняемого теста.\n");
            }
            for (var exclusion : plan.exclusions()) {
                coverage.append("- ").append(exclusion).append('\n');
            }
        }
        Files.writeString(tests.resolve("test-coverage.md"), coverage);
    }

    private static List<EsqlMapperTestGenerator.Fixture> readFixtures(Path directory) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        var fixtures = new ArrayList<EsqlMapperTestGenerator.Fixture>();
        try (var entries = Files.list(directory)) {
            var scenarios = entries.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Files.exists(path.resolve("input.xml"), LinkOption.NOFOLLOW_LINKS)
                            || Files.exists(path.resolve("expected.xml"), LinkOption.NOFOLLOW_LINKS))
                    .sorted().limit(51).toList();
            if (scenarios.size() > 50) {
                throw new IllegalArgumentException("Expected at most 50 XML scenarios in " + directory);
            }
            for (var scenario : scenarios) {
                fixtures.add(new EsqlMapperTestGenerator.Fixture(scenario.getFileName().toString(),
                        readFixture(scenario.resolve("input.xml")), readFixture(scenario.resolve("expected.xml"))));
            }
        }
        return List.copyOf(fixtures);
    }

    private static String readFixture(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1_048_576) {
            throw new IllegalArgumentException("Expected a regular XML fixture of at most 1 MiB: " + path);
        }
        return Files.readString(path);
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
                checkString(branch.condition());
                branch.whenTrue().forEach(this::check);
                branch.whenFalse().forEach(this::check);
            }
            default -> throw new UnboundField("Review this operation before binding the XML fields.");
        }
    }

    private void checkString(Value value) {
        switch (value) {
            case Text ignored -> { }
            case EsqlMapping.NullValue ignored -> {
            }
            case EsqlMapping.Operation operation -> operation.arguments().forEach(this::checkString);
            case Read read -> {
                if (!STRING.equals(valueType(field(read.path())))) {
                    throw new UnboundField("Only text fields are supported in draft comparisons and COALESCE.");
                }
            }
            case Coalesce coalesce -> coalesce.arguments().forEach(this::checkString);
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
        var source = new StringBuilder();
        var hooks = new StringBuilder();
        int n = 0;
        int phaseNumber = 0;
        for (var phase : phases(regions)) {
            String name = ++phaseNumber == 1 ? "mapDraft" : "mapDraftPhase" + phaseNumber;
            source.append("    public final ").append(imports.reference(output.javaType())).append(' ').append(name).append('(')
                    .append(imports.reference(input.javaType())).append(" input) {\n")
                .append("        java.util.Objects.requireNonNull(input, \"input\");\n");
            var block = new ArrayList<Statement>();
            boolean updating = false;
            for (var region : phase) {
                if (region.manual()) {
                    emitBlock(block, source, updating, "        ");
                    block.clear();
                    emitHook(region, ++n, source, hooks);
                    updating = true;
                } else {
                    block.addAll(region.statements());
                }
            }
            emitBlock(block, source, updating, "        ");
            source.append("        return target;\n    }\n");
        }
        source.append(mappingMethods).append(mappings.methods()).append(hooks);
        return mappings.mapper(packageName, mapper, source);
    }

    private void emitBlock(List<Statement> block, StringBuilder source, boolean updating, String indent) {
        int start = 0;
        for (int i = 0; i < block.size(); i++) {
            if (block.get(i) instanceof Assign assign && nestedDelete(assign)) {
                emitFields(block.subList(start, i), source, updating, indent);
                clearPrevious(EsqlXsdMapStructGenerator.Field.from(field(assign.target())), source, indent);
                start = i + 1;
                updating = true;
            } else if (block.get(i) instanceof Branch branch && needsGuard(branch, updating)) {
                emitFields(block.subList(start, i), source, updating, indent);
                source.append(indent).append("if (").append(mappings.condition(branch, null)).append(") {\n");
                emitBlock(branch.whenTrue(), source, true, indent + "    ");
                if (!branch.whenFalse().isEmpty()) {
                    source.append(indent).append("} else {\n");
                    emitBlock(branch.whenFalse(), source, true, indent + "    ");
                }
                source.append(indent).append("}\n");
                start = i + 1;
                updating = true;
            }
        }
        emitFields(block.subList(start, block.size()), source, updating, indent);
    }

    private void emitFields(List<Statement> block, StringBuilder source, boolean updating, String indent) {
        var groups = mappings.group(block);
        if (groups.isEmpty()) {
            if (!updating) {
                source.append(indent).append("var target = new ").append(imports.reference(output.javaType())).append("();\n");
            }
            return;
        }
        var tree = new EsqlOutputTree();
        groups.keySet().forEach(tree::add);
        String method = ++blockNumber == 1 ? "mapFields" : "mapFields" + blockNumber;
        boolean preserveParents = updating && groups.entrySet().stream().anyMatch(entry ->
            entry.getKey().steps().size() > 1 && nullableParent(entry.getValue()));
        mappingMethods.append("\n    @BeanMapping(ignoreByDefault = true");
        if (preserveParents) {
            mappingMethods.append(", nullValuePropertyMappingStrategy = org.mapstruct.NullValuePropertyMappingStrategy.IGNORE");
        }
        mappingMethods.append(")\n");
        mappings.appendGrouped(mappingMethods, groups, updating, preserveParents);
        groups.forEach((field, rules) -> {
            if (preserveParents && field.steps().size() > 1 && nullableParent(rules)) {
                clearPrevious(field, source, indent);
            }
        });
        mappingMethods.append("    protected abstract ");
        if (updating) {
            mappingMethods.append("void ").append(method).append("(")
                .append(imports.reference(input.javaType())).append(" input, @MappingTarget ").append(imports.reference(output.javaType()))
                .append(" target);\n");
            tree.update(source, indent, method);
        } else {
            mappingMethods.append(imports.reference(output.javaType())).append(" ").append(method)
                .append("(").append(imports.reference(input.javaType())).append(" input);\n");
            source.append(indent).append("var target = ").append(method).append("(input);\n")
                .append(tree.cleanup());
        }
    }

    private boolean nullableParent(List<Statement> rules) {
        return rules.getLast() instanceof Assign assign && assign.value() instanceof Read read
            && !EsqlFieldMappings.requiredParents(EsqlXsdMapStructGenerator.Field.from(field(read.path())));
    }

    private static void clearPrevious(EsqlXsdMapStructGenerator.Field field, StringBuilder source, String indent) {
        var checks = new ArrayList<String>();
        var path = "target";
        for (var parent : field.steps().subList(0, field.steps().size() - 1)) {
            path += "." + parent.getter() + "()";
            checks.add(path + " != null");
        }
        source.append(indent).append("if (").append(String.join(" && ", checks)).append(") {\n")
            .append(indent).append("    ").append(path).append(".").append(field.steps().getLast().setter())
            .append("(null);\n").append(indent).append("}\n");
    }

    private boolean nestedDelete(Statement statement) {
        return switch (statement) {
            case Assign assign -> assign.value() instanceof EsqlMapping.NullValue
                    && field(assign.target()).steps().size() > 1;
            case Branch branch -> branch.whenTrue().stream().anyMatch(this::nestedDelete)
                    || branch.whenFalse().stream().anyMatch(this::nestedDelete);
            default -> false;
        };
    }

    private boolean needsGuard(Branch branch, boolean updating) {
        if (nestedDelete(branch)) {
            return true;
        }
        for (var group : mappings.group(List.of(branch)).entrySet()) {
            boolean primitive = BOXED.containsKey(group.getKey().steps().getLast().javaType());
            if ((updating || primitive) && !alwaysAssigned(group.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean alwaysAssigned(List<Statement> rules) {
        return rules.stream().anyMatch(rule -> rule instanceof Assign
            || rule instanceof Branch branch && alwaysAssigned(branch.whenTrue()) && alwaysAssigned(branch.whenFalse()));
    }

    private void emitHook(Region region, int n, StringBuilder source, StringBuilder hooks) {
        source.append("        var replacement").append(n).append(" = todo").append(n)
                .append("(input, target);\n")
                .append("        if (replacement").append(n).append(" != null) {\n")
                .append("            target = replacement").append(n).append(";\n")
                .append("        }\n");
        hooks.append("\n    protected ").append(imports.reference(output.javaType())).append(" todo").append(n).append('(')
                .append(imports.reference(input.javaType())).append(" input, ").append(imports.reference(output.javaType())).append(" current) {\n")
                .append("        // TODO ESQL ").append(region.location()).append(" [")
                .append(region.construct()).append("]: ").append(region.todo()).append('\n')
                .append("        return null;\n    }\n");
        if (region.continuation()) {
            source.append("        if (!continueAfter").append(n).append("(input, target)) {\n")
                    .append("            return target;\n        }\n");
            hooks.append("\n    protected boolean continueAfter").append(n).append('(')
                    .append(imports.reference(input.javaType())).append(" input, ").append(imports.reference(output.javaType())).append(" current) {\n")
                    .append("        // TODO ESQL ").append(region.location()).append(" [")
                    .append(region.construct()).append("]: Return false if the original branch exits here.\n")
                    .append("        return true;\n    }\n");
        }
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
