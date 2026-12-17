package ru.petrovov.iib_camel.converter;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConverterConsoleEncodingTest {

    private static final Charset OEM = Charset.forName("IBM866");
    private static final Charset ANSI = Charset.forName("windows-1251");

    @TempDir
    Path temporary;

    @Test
    void helpUsesTheOutputStreamCharsetInsteadOfTheJvmDefault() {
        var output = new ByteArrayOutputStream();
        try (var stdout = new PrintStream(output, true, OEM);
             var stderr = new PrintStream(new ByteArrayOutputStream(), true, ANSI)) {
            var command = ConverterApplication.commandLine(stdout, stderr);
            assertEquals(0, command.execute("--help"));
            assertTrue(output.toString(OEM).contains("Миграция IIB"));
            output.reset();
            assertEquals(0, command.execute("esql-mapstruct", "--help"));
            assertTrue(output.toString(OEM).contains("Сгенерировать исходник MapStruct"));
            assertFalse(output.toString(StandardCharsets.UTF_8).contains("Сгенерировать исходник"));
        }
    }

    @Test
    void errorsUseTheErrorStreamCharsetAndDoNotGoToStdout() {
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        try (var stdout = new PrintStream(output, true, OEM);
             var stderr = new PrintStream(errors, true, ANSI)) {
            var command = ConverterApplication.commandLine(stdout, stderr);
            assertEquals(1, command.execute("--неизвестно"));
            assertTrue(errors.toString(ANSI).contains("Ошибка аргументов"));
            assertTrue(errors.toString(ANSI).contains("--неизвестно"));
            errors.reset();
            var missing = temporary.resolve("отсутствует.esql");
            assertEquals(2, command.execute("esql-mapstruct", "--input", missing.toString(),
                    "--output", temporary.resolve("result").toString()));
            assertTrue(errors.toString(ANSI).contains("отсутствует.esql"));
            assertEquals(0, output.size());
        }
    }

    @Test
    void markdownReportsStayUtf8WhenConsoleIsUsingAnOemCodePage() throws Exception {
        var esql = temporary.resolve("input.esql");
        Files.writeString(esql, """
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  PROPAGATE TO TERMINAL 'out';
                  RETURN FALSE;
                END; END MODULE;
                """);
        var outputDirectory = temporary.resolve("result");
        var unused = temporary.resolve("unused.xsd");
        var errors = new ByteArrayOutputStream();
        try (var stdout = new PrintStream(new ByteArrayOutputStream(), true, OEM);
             var stderr = new PrintStream(errors, true, OEM)) {
            var command = ConverterApplication.commandLine(stdout, stderr);
            assertEquals(2, command.execute("esql-mapstruct", "--split-flow",
                    "--input", esql.toString(), "--source-xsd", unused.toString(),
                    "--target-xsd", unused.toString(), "--output", outputDirectory.toString()));
            assertTrue(errors.toString(OEM).contains("Нельзя выделить один XML-маппинг"));
            assertTrue(Files.readString(outputDirectory.resolve("flow-report.md"), StandardCharsets.UTF_8)
                    .contains("Маппер не сгенерирован"));
        }
    }
}
