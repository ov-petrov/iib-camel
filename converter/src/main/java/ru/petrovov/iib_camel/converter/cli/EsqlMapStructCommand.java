package ru.petrovov.iib_camel.converter.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructBindingFile;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructCompiler;

@Command(name = "esql-mapstruct", mixinStandardHelpOptions = true,
        description = "Сгенерировать исходник MapStruct для поддерживаемого ESQL XML-маппинга.")
public final class EsqlMapStructCommand implements Callable<Integer> {

    @Option(names = "--input", required = true, description = "Входной ESQL-файл.")
    Path input;

    @Option(names = "--bindings", required = true, description = "UTF-8 .properties с путями и Java DTO.")
    Path bindingsFile;

    @Option(names = "--output", required = true, description = "Корень каталога для Java-исходников.")
    Path output;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        var command = spec.commandLine();
        try (var reader = Files.newBufferedReader(bindingsFile)) {
            var bindings = EsqlMapStructBindingFile.read(reader);
            var source = EsqlMapStructCompiler.compile(Files.readString(input), bindings);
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
            command.getOut().println(destination);
            return 0;
        } catch (IllegalArgumentException | IOException e) {
            command.getErr().println("ESQL → MapStruct: " + e.getMessage());
            return 2;
        }
    }
}
