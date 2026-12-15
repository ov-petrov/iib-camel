package ru.petrovov.iib_camel.experiment.exxeta;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExxetaProbeTest {

    @Test
    void exposesStructureAndPositionForTheCombinedFixture() {
        var stdout = new ByteArrayOutputStream();
        try (var output = new PrintStream(stdout, true, StandardCharsets.UTF_8)) {
            assertEquals(0, ExxetaProbe.run(new String[]{"fixtures/combined.esql"}, output, output));
        }
        String report = stdout.toString(StandardCharsets.UTF_8);
        for (String finding : new String[]{"4:9 DECLARE_REFERENCE", "5:9 CREATE_AS", "6:9 CALL",
                "7:9 DECLARE_ROW", "8:28 SELECT_DATABASE where", "11:9 FOR", "12:13 SET_VALUE",
                "12:48 INDEX", "15:48 SUBSTRING", "18:5 PROCEDURE endLine=20"}) {
            assertTrue(report.contains(finding), report);
        }
        assertFalse(report.contains("Database.Labels"), report);
    }

    @Test
    void reportsTheFirstErrorWithoutInventingAPartialTreeAndContinuesWithNextFile() {
        var stdout = new ByteArrayOutputStream();
        try (var output = new PrintStream(stdout, true, StandardCharsets.UTF_8)) {
            assertEquals(1, ExxetaProbe.run(new String[]{"fixtures/broken-then-valid.esql",
                    "fixtures/single-statement-routine.esql"}, output, output));
        }
        String report = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(report.contains("PARSE_ERROR line=3; no partial tree returned"), report);
        assertTrue(report.contains("6:5 FUNCTION endLine=7"), report);
        assertFalse(report.contains(" FOR"), report);
    }
}
