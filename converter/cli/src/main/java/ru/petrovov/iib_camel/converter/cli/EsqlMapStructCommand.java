package ru.petrovov.iib_camel.converter.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import ru.petrovov.iib_camel.converter.esql.mapstruct.*;

import javax.xml.namespace.QName;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "esql-mapstruct", mixinStandardHelpOptions = true,
        description = "Сгенерировать исходник MapStruct для поддерживаемого ESQL XML-маппинга.")
public final class EsqlMapStructCommand implements Callable<Integer> {

    @Option(names = "--input", required = true, description = "Входной ESQL-файл.")
    Path input;

    @Option(names = "--bindings", description = "Ручной режим: UTF-8 .properties с путями и Java DTO.")
    Path bindingsFile;

    @Option(names = "--source-xsd", description = "Входная XSD в режиме генерации DTO.")
    Path sourceXsd;

    @Option(names = "--target-xsd", description = "Выходная XSD в режиме генерации DTO.")
    Path targetXsd;

    @Option(names = "--source-root", description = "QName входного корня: {URI}имя или имя.")
    String sourceRoot;

    @Option(names = "--target-root", description = "QName выходного корня: {URI}имя или имя.")
    String targetRoot;

    @Option(names = "--package", description = "Пакет маппера и основа пакетов DTO (по умолчанию esql.generated).")
    String packageName;

    @Option(names = "--mapper", description = "Имя класса маппера (по умолчанию EsqlMapper).")
    String mapperName;

    @Option(names = "--output", required = true, description = "Корень каталога для Java-исходников.")
    Path output;

    @Option(names = "--split-flow", description = "Отделить XML-маппинг от поведения Compute и записать flow-report.md.")
    boolean splitFlow;

    @Option(names = "--draft-mapper", description = "Создать неполный XML-маппер с TODO вместо непреобразованных участков.")
    boolean draftMapper;

    @Option(names = "--generate-test", description = "Создать JUnit-тест для --draft-mapper.")
    boolean generateTest;

    @Option(names = "--test-fixtures", description = "Каталог сценариев с input.xml и expected.xml для JUnit-теста.")
    Path testFixtures;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        var command = spec.commandLine();
        try {
            boolean emitTests = generateTest || testFixtures != null;
            if (emitTests && (!draftMapper || bindingsFile != null || splitFlow)) {
                throw new IllegalArgumentException("--generate-test and --test-fixtures require --draft-mapper");
            }
            var esql = Files.readString(input);
            if (bindingsFile != null) {
                if (sourceXsd != null || targetXsd != null || sourceRoot != null
                        || targetRoot != null || packageName != null || mapperName != null || splitFlow || draftMapper) {
                    throw new IllegalArgumentException("--bindings cannot be used with XSD mode options");
                }
                command.getOut().println(generateFromBindings(esql));
            } else {
                if (sourceXsd == null || targetXsd == null) {
                    throw new IllegalArgumentException("Specify --bindings or both --source-xsd and --target-xsd");
                }
                if (draftMapper) {
                    var summary = EsqlDraftMapStruct.generate(esql, sourceXsd, targetXsd, root(sourceRoot),
                            root(targetRoot), packageName == null ? "esql.generated" : packageName,
                            mapperName == null ? "EsqlMapper" : mapperName, output, command.getErr(),
                            emitTests, testFixtures);
                    command.getOut().println("Черновик XML-маппера: %d присваиваний XML, %d TODO · %s"
                            .formatted(summary.assignments(), summary.todos(), output));
                    if (summary.assignments() == 0) {
                        command.getErr().println("Ни одного присваивания XML не перенесено. См. draft-report.md.");
                    }
                    return 0;
                }
                if (splitFlow) {
                    return generateSplitFlow(esql);
                }
                generateFromSchemas(esql, output, null, false);
                command.getOut().println(output);
            }
            return 0;
        } catch (Exception e) {
            command.getErr().println("ESQL → MapStruct: " + e.getMessage());
            return 2;
        }
    }

    private EsqlLookupPlan generateFromSchemas(String esql, Path destination, EsqlRoutineExpansion.Expanded expanded,
                                               boolean iterative) throws Exception {
        return EsqlXsdMapStructCompiler.generate(esql, sourceXsd, targetXsd, root(sourceRoot), root(targetRoot),
                packageName == null ? "esql.generated" : packageName,
                mapperName == null ? "EsqlMapper" : mapperName, destination, spec.commandLine().getErr(),
                expanded, iterative);
    }

    private int generateSplitFlow(String esql) throws Exception {
        var target = output.toAbsolutePath().normalize();
        if (target.getParent() == null || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Output directory must not already exist: " + output);
        }
        var expanded = EsqlRoutineExpansion.expandMapped(esql, true);
        var standard = EsqlFlowProjection.review(expanded, false);
        boolean iterative = EsqlIterationProfile.applies(standard.payload() == null ? expanded.text() : standard.payload());
        var projection = iterative ? EsqlFlowProjection.review(expanded, true) : standard;
        var parent = Files.createDirectories(target.getParent());
        var staging = Files.createTempDirectory(parent, ".esql-split-");
        try {
            var bundle = staging.resolve("result");
            String failure = null;
            String compilerFailure = null;
            EsqlLookupPlan lookups = null;
            if (projection.payload() == null) {
                failure = "Нельзя выделить один XML-маппинг. Смотрите причины и позиции в отчёте.";
            } else {
                try {
                    boolean collectionMapping = iterative && EsqlIterationProfile.applies(projection.payload());
                    lookups = generateFromSchemas(projection.payload(), bundle, expanded, collectionMapping);
                } catch (IllegalArgumentException | IOException e) {
                    failure = e.getMessage() == null ? "Ошибка анализа XML-маппинга" : e.getMessage();
                    compilerFailure = failure;
                }
            }
            if (failure != null) {
                Files.createDirectory(bundle);
            }
            var reportEvents = List.copyOf(projection.events());
            if (iterative && failure != null && standard.payload() == null) {
                reportEvents = java.util.stream.Stream.concat(
                        standard.events().stream().filter(event -> !"UNSAFE".equals(event.kind())),
                        projection.events().stream().filter(event -> "UNSAFE".equals(event.kind())
                                || "CALL".equals(event.kind()) || "ROUTINE_CALL".equals(event.kind())
                                || "FALLTHROUGH".equals(event.kind()) || event.kind().startsWith("DB_")
                                || "STRUCTURE_CANDIDATE".equals(event.kind())))
                        .distinct().toList();
            }
            Files.writeString(bundle.resolve("flow-report.md"), EsqlFlowReport.render(reportEvents, failure, lookups));
            Files.writeString(bundle.resolve("flow-diagnostics.md"),
                    EsqlMappingDiagnostics.render(esql, reportEvents, failure == null, compilerFailure));
            Files.move(bundle, target);
            spec.commandLine().getOut().println(output);
            if (failure != null) {
                spec.commandLine().getErr().println("ESQL → MapStruct: " + failure);
                return 2;
            }
            return 0;
        } finally {
            try (var paths = Files.walk(staging)) {
                for (var entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            }
        }
    }

    private Path generateFromBindings(String esql) throws IOException {
        try (var reader = Files.newBufferedReader(bindingsFile)) {
            var bindings = EsqlMapStructBindingFile.read(reader);
            var source = EsqlMapStructCompiler.compile(esql, bindings);
            var directory = output.resolve(bindings.packageName().replace('.', '/'));
            Files.createDirectories(directory);
            var destination = directory.resolve(bindings.mapperName() + ".java");
            var temporary = Files.createTempFile(directory, ".mapper-", ".tmp");
            try {
                Files.writeString(temporary, source);
                Files.move(temporary, destination);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return destination;
        }
    }

    private static QName root(String name) {
        return name == null ? null : QName.valueOf(name);
    }
}
