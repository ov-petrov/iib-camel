package ru.petrovov.iib_camel.experiment.exxeta;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExxetaTrialTest {

    @TempDir
    Path temp;

    @Test
    void successfulSyntaxAndBlockedConversionProduceBothSummariesWithoutChangingInput() throws Exception {
        Path input = Path.of("fixtures/combined.esql").toAbsolutePath().normalize();
        String original = Files.readString(input);
        Path output = temp.resolve("trial results");
        var seen = new ArrayList<String>();
        try (var console = new PrintStream(new ByteArrayOutputStream())) {
            int exit = ExxetaTrial.run(arguments(input, output), console, console, command -> {
                seen.addAll(command);
                Path bundle = Path.of(command.get(command.indexOf("--output") + 1));
                Files.createDirectory(bundle);
                Files.writeString(bundle.resolve("flow-diagnostics.md"), "# Converter limited");
                return 2;
            });
            assertEquals(2, exit);
        }

        assertEquals(input.toString(), seen.get(seen.indexOf("--input") + 1));
        assertTrue(seen.contains("--split-flow"));
        assertTrue(seen.contains("Result"));
        assertEquals(original, Files.readString(input));
        assertTrue(Files.exists(output.resolve("flow-diagnostics.md")));
        String syntax = Files.readString(output.resolve("esql-syntax.md"));
        assertTrue(syntax.contains("EXXETA: PARSED"), syntax);
        assertTrue(syntax.contains("Конвертер: код возврата 2"), syntax);
        assertTrue(syntax.contains("SELECT_DATABASE where · 8:28"), syntax);
        assertFalse(syntax.contains("Database.Labels"), syntax);
        assertFalse(syntax.contains("Catalog"), syntax);
        try (var results = Files.list(output)) {
            assertEquals(List.of("esql-syntax.md", "flow-diagnostics.md"),
                    results.map(file -> file.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void parserRejectionDoesNotBlockConverterOrChangeItsExitCode() throws Exception {
        Path output = temp.resolve("output");
        Path input = Path.of("fixtures/broken-then-valid.esql");
        try (var console = new PrintStream(new ByteArrayOutputStream())) {
            assertEquals(0, ExxetaTrial.run(arguments(input, output), console, console, command -> {
                Path bundle = Path.of(command.get(command.indexOf("--output") + 1));
                Files.createDirectory(bundle);
                Files.writeString(bundle.resolve("flow-diagnostics.md"), "# Converter status");
                return 0;
            }));
        }
        String report = Files.readString(output.resolve("esql-syntax.md"));
        assertTrue(report.contains("EXXETA: PARSE_ERROR line=3"), report);
        assertTrue(report.contains("Конвертер: код возврата 0"), report);
    }

    @Test
    void refusesToUseAnExistingOutputDirectory() throws Exception {
        Path output = Files.createDirectory(temp.resolve("existing"));
        Path marker = Files.writeString(output.resolve("keep.txt"), "preserve");
        var console = new ByteArrayOutputStream();
        try (var stream = new PrintStream(console)) {
            assertEquals(2, ExxetaTrial.run(arguments(Path.of("fixtures/combined.esql"), output),
                    stream, stream, command -> { throw new AssertionError("converter ran"); }));
        }
        assertEquals("preserve", Files.readString(marker));
        assertTrue(console.toString().contains("must be a new directory"));
    }

    private String[] arguments(Path input, Path output) throws Exception {
        Path converter = temp.resolve("converter test.jar");
        if (!Files.exists(converter)) {
            Files.createFile(converter);
        }
        return new String[]{"--converter", converter.toString(), "--input", input.toString(),
                "--source-xsd", temp.resolve("source tree.xsd").toString(),
                "--target-xsd", temp.resolve("target tree.xsd").toString(),
                "--output", output.toString(), "--target-root", "Result"};
    }
}
