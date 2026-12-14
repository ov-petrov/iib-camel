package ru.petrovov.iib_camel.converter.cli;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortableExamplesTest {

    private static final Path EXAMPLES = Path.of("..", "examples");

    @TempDir
    Path temporary;

    @Test
    void runsInventoryAgainstTheBundledExample() {
        var output = temporary.resolve("inventory");
        execute(new AnalyzeCommand(), "--inventory", "--input", EXAMPLES.resolve("analyze/inventory").toString(),
                "--output", output.toString());
        assertTrue(Files.isRegularFile(output.resolve("project-inventory.json")));
        assertTrue(Files.isRegularFile(output.resolve("system-overview.md")));
    }

    @Test
    void usesTheBundledBindingsToGenerateTheDocumentedMapper() throws Exception {
        var output = temporary.resolve("mapper");
        execute(new EsqlMapStructCommand(), "--input", "src/test/resources/esql/mapping/soap/map.esql",
                "--bindings", EXAMPLES.resolve("esql-mapstruct/soap.properties").toString(),
                "--output", output.toString());
        assertTrue(Files.readString(output.resolve("example/generated/SoapMapper.java")).contains("@org.mapstruct.Mapper"));
    }

    private static void execute(Object action, String... args) {
        var messages = new StringWriter();
        var writer = new PrintWriter(messages, true);
        int result = new CommandLine(action).setOut(writer).setErr(writer).execute(args);
        assertEquals(0, result, messages::toString);
    }
}
