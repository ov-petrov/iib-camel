package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import picocli.CommandLine;
import ru.petrovov.iib_camel.converter.cli.EsqlMapStructCommand;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlRecoveryTest {

    private static final String MODULE = """
            CREATE COMPUTE MODULE Demo
            CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
            %s
              RETURN TRUE;
            END;
            END MODULE;
            """;

    @Test
    void reportsSeveralIndependentIssuesInOneCliPassWithoutEmittingJava(@TempDir Path temp) throws Exception {
        var source = MODULE.formatted("""
                  FOR shade AS InputRoot.XMLNSC.Palette."Color-List".Color[] DO
                    CREATE LASTCHILD OF OutputRoot.XMLNSC.Print NAME 'Chip';
                    DECLARE chipRef REFERENCE TO OutputRoot.XMLNSC.Print.Chip[<];
                    SET chipRef.Id = shade.Code;
                  END FOR;
                  PROPAGATE TO LABEL 'side';
                  DELETE FIELD OutputRoot.XMLNSC.Print.Legend;
                  SET OutputRoot.XMLNSC.Print.Title = 'example';""".indent(2).stripTrailing());
        var esql = Files.writeString(temp.resolve("input.esql"), "\uFEFF" + source.replace("\n", "\r\n"));
        var schema = Files.writeString(temp.resolve("sample.xsd"),
                "<schema xmlns=\"http://www.w3.org/2001/XMLSchema\"/>");
        var output = temp.resolve("generated");
        var diagnostics = new StringWriter();
        var command = new CommandLine(new EsqlMapStructCommand())
                .setErr(new PrintWriter(diagnostics)).setOut(new PrintWriter(diagnostics));

        assertEquals(2, command.execute("--input", esql.toString(), "--source-xsd", schema.toString(),
                "--target-xsd", schema.toString(), "--output", output.toString(), "--split-flow"),
                diagnostics.toString());
        try (var files = Files.list(output)) {
            assertEquals(List.of("flow-report.md"), files.map(f -> f.getFileName().toString()).toList());
        }
        var report = Files.readString(output.resolve("flow-report.md"));
        for (String location : List.of("3:3", "4:5", "5:5", "9:3")) {
            assertTrue(report.contains("### STRUCTURE_CANDIDATE · " + location), report);
        }
        assertTrue(report.contains("Color[] DO\n"), report);
        assertTrue(report.contains("CREATE LASTCHILD OF OutputRoot.XMLNSC.Print NAME 'Chip';"), report);
        assertTrue(report.contains("Chip[<];") && report.contains("индексу"), report);
        assertTrue(report.contains("DELETE FIELD OutputRoot.XMLNSC.Print.Legend;"), report);
        assertTrue(report.contains("### CANDIDATE · 8:3") && report.contains("PROPAGATE TO LABEL 'side';"), report);
        assertTrue(report.contains("Условие не определено."), report);
        assertFalse(report.contains("### PAYLOAD"), report);
    }

    @Test
    void keepsLaterUnknownEditsAndIgnoresQuotedWordsCommentsAndHeaders() {
        var source = MODULE.formatted("""
                  nested: LOOP
                    IF IsReady() THEN LEAVE nested; END IF;
                  END LOOP nested;
                  SET OutputRoot.XMLNSC.Print."FOR" = 'CREATE; FOR; CASE;';
                  /* CREATE FIELD x; */ -- DELETE FIELD sample;
                  CREATE LASTCHILD OF OutputRoot DOMAIN 'MQRFH2';
                  SET OutputRoot.MQRFH2[<].Flag = 'X';
                  DECLARE CONTINUE HANDLER FOR SQLSTATE LIKE 'U%' BEGIN
                    RESIGNAL;
                  END;
                  MOVE cursor NEXTSIBLING;
                  MysteryOp x;
                  DELETE FROM Database.Paint AS P WHERE P.Id = 1;""".indent(2).stripTrailing());
        var result = EsqlFlowProjection.review(source);
        assertNull(result.payload());
        assertEquals(List.of("LOOP", "MOVE cursor NEXTSIBLING;", "MysteryOp x;"), structures(result));
        assertTrue(result.events().stream().anyMatch(event -> event.kind().equals("DB_WRITE")));
    }

    @Test
    void preservesTheSafePrefixAndOpeningPositionForBrokenLexicalInput() {
        var source = MODULE.formatted("""
                  FOR row AS InputRoot.XMLNSC.Sheet.Row[] DO
                    PROPAGATE;
                  END FOR;
                  /* unfinished
                  DELETE FIELD OutputRoot.XMLNSC.Sheet;""".indent(2).stripTrailing());
        assertThrows(IllegalArgumentException.class, () -> EsqlFlowProjection.project(source));
        var result = EsqlFlowProjection.review(source);
        assertNull(result.payload());
        var first = result.events().getFirst();
        assertEquals("UNSAFE", first.kind());
        assertEquals(6, first.line());
        assertEquals(3, first.column());
        assertTrue(first.detail().contains("только часть"));
        assertEquals(List.of("FOR row AS InputRoot.XMLNSC.Sheet.Row[] DO"), structures(result));
        assertEquals(List.of("PROPAGATE;"), result.events().stream().filter(e -> e.kind().equals("CANDIDATE"))
                .map(Event::statement).toList());
    }

    @Test
    void namesTheUnexpectedDirectiveAndStillFindsLaterTreeOperations() {
        var result = EsqlFlowProjection.review("BROKER SCHEMA demo\nDIRECTIVE sample;\n"
                + MODULE.formatted("CREATE FIELD OutputRoot.XMLNSC.Print;"));
        assertNull(result.payload());
        var first = result.events().getFirst();
        assertEquals(2, first.line());
        assertEquals(1, first.column());
        assertTrue(first.statement().contains("expected CREATE COMPUTE MODULE, found DIRECTIVE"));
        assertEquals(List.of("CREATE FIELD OutputRoot.XMLNSC.Print;"), structures(result));
    }

    @Test
    void doesNotChangeStructuredMappings() {
        var source = MODULE.formatted("SET OutputRoot.XMLNSC.Print.Title = 'example';");
        var result = EsqlFlowProjection.review(source);
        assertNotNull(result.payload());
        assertEquals(1, EsqlMapStructParser.parse(result.payload()).statements().size());
        assertTrue(structures(result).isEmpty());
    }

    private static List<String> structures(EsqlFlowProjection.Result result) {
        return result.events().stream().filter(e -> e.kind().equals("STRUCTURE_CANDIDATE"))
                .map(Event::statement).toList();
    }
}
