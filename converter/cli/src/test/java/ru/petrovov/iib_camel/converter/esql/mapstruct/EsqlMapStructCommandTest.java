package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import ru.petrovov.iib_camel.converter.cli.EsqlMapStructCommand;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlMapStructCommandTest {

    private static final String BINDINGS = """
            package=example.generated
            mapper=SimpleMapper
            inputType=example.dto.Request
            outputType=example.dto.Result
            input.code={https://example.test/soap/request}Request/{https://example.test/soap/request}Code
            output.id={urn:example:result}Result/{urn:example:result}Id
            """;

    private static final String ESQL = """
            CREATE COMPUTE MODULE Simple
                DECLARE rq NAMESPACE 'https://example.test/soap/request';
                DECLARE rs NAMESPACE 'urn:example:result';
                CREATE FUNCTION Main() RETURNS BOOLEAN
                BEGIN
                    SET OutputRoot.XMLNSC.rs:Result.rs:Id = InputRoot.XMLNSC.rq:Request.rq:Code;
                    RETURN TRUE;
                END;
            END MODULE;
            """;

    @TempDir
    Path directory;

    @Test
    void generatesJavaSourceWithoutReplacingTheExistingFile() throws Exception {
        var input = Files.writeString(directory.resolve("Simple.esql"), ESQL);
        var bindings = Files.writeString(directory.resolve("mapping.properties"), BINDINGS);
        var target = directory.resolve("generated");
        var errors = new StringWriter();
        var command = new CommandLine(new EsqlMapStructCommand());
        command.setErr(new PrintWriter(errors));

        assertEquals(0, execute(command, input, bindings, target), errors::toString);
        var javaFile = target.resolve("example/generated/SimpleMapper.java");
        var code = Files.readString(javaFile);
        assertTrue(code.contains("package example.generated;"));
        assertTrue(code.contains("@org.mapstruct.Mapper"));
        assertTrue(code.contains("input.code()"));

        assertEquals(2, execute(command, input, bindings, target));
        assertEquals(code, Files.readString(javaFile));
    }

    @Test
    void unsupportedStatementDoesNotCreateAnOutputDirectory() throws Exception {
        var input = Files.writeString(directory.resolve("Simple.esql"),
                ESQL.replace("RETURN TRUE;", "PROPAGATE TO TERMINAL 'out1';\nRETURN TRUE;"));
        var bindings = Files.writeString(directory.resolve("mapping.properties"), BINDINGS);
        var target = directory.resolve("generated");
        var errors = new StringWriter();
        var command = new CommandLine(new EsqlMapStructCommand());
        command.setErr(new PrintWriter(errors));

        assertEquals(2, execute(command, input, bindings, target));
        assertTrue(errors.toString().contains("PROPAGATE"));
        assertFalse(Files.exists(target));
    }

    @Test
    void rejectsDuplicateKeysAndUnrecognizedMetadata() {
        assertThrows(IllegalArgumentException.class,
                () -> EsqlMapStructBindingFile.read(new StringReader(BINDINGS + "mapper=Other\n")));
        assertThrows(IllegalArgumentException.class,
                () -> EsqlMapStructBindingFile.read(new StringReader(BINDINGS + "unexpected=value\n")));
    }

    private static int execute(CommandLine command, Path input, Path bindings, Path target) {
        return command.execute("--input", input.toString(), "--bindings", bindings.toString(),
                "--output", target.toString());
    }
}
