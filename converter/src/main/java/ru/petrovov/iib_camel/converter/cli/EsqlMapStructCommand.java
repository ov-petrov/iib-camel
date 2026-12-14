package ru.petrovov.iib_camel.converter.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import javax.xml.namespace.QName;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructBindingFile;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructCompiler;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructCompiler;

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

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        var command = spec.commandLine();
        try {
            var esql = Files.readString(input);
            if (bindingsFile != null) {
                if (sourceXsd != null || targetXsd != null || sourceRoot != null
                        || targetRoot != null || packageName != null || mapperName != null) {
                    throw new IllegalArgumentException("--bindings cannot be used with XSD mode options");
                }
                command.getOut().println(generateFromBindings(esql));
            } else {
                if (sourceXsd == null || targetXsd == null) {
                    throw new IllegalArgumentException("Specify --bindings or both --source-xsd and --target-xsd");
                }
                EsqlXsdMapStructCompiler.generate(esql, sourceXsd, targetXsd, root(sourceRoot), root(targetRoot),
                        packageName == null ? "esql.generated" : packageName,
                        mapperName == null ? "EsqlMapper" : mapperName, output, command.getErr());
                command.getOut().println(output);
            }
            return 0;
        } catch (Exception e) {
            command.getErr().println("ESQL → MapStruct: " + e.getMessage());
            return 2;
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
