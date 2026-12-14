package ru.petrovov.iib_camel.converter.cli;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlRepeatReportTest {

    @Test
    void reportsBothTheEmptyListGuardAndThePostTestLoopWithoutGeneratingPartialJava(@TempDir Path temp)
            throws Exception {
        var input = Files.writeString(temp.resolve("sample.esql"), """
                CREATE COMPUTE MODULE LastReading
                  CREATE FUNCTION Main() RETURNS BOOLEAN
                  BEGIN
                    DECLARE series REFERENCE TO InputRoot.XMLNSC.Series;
                    IF CARDINALITY(series.Reading[]) = 0 THEN
                      SET OutputRoot.XMLNSC.Summary.Latest = 'empty';
                    ELSE
                      DECLARE pos INTEGER 1;
                      DECLARE total INTEGER CARDINALITY(series.Reading[]);
                      REPEAT
                        SET OutputRoot.XMLNSC.Summary.Latest = series.Reading[pos];
                        SET pos = pos + 1;
                      UNTIL pos > total
                      END REPEAT;
                    END IF;
                    RETURN TRUE;
                  END;
                END MODULE;
                """);
        var source = Files.writeString(temp.resolve("source.xsd"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Series">
                    <xs:complexType><xs:sequence>
                      <xs:element name="Reading" type="xs:string" minOccurs="0" maxOccurs="unbounded"/>
                    </xs:sequence></xs:complexType>
                  </xs:element>
                </xs:schema>
                """);
        var target = Files.writeString(temp.resolve("target.xsd"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Summary">
                    <xs:complexType><xs:sequence>
                      <xs:element name="Latest" type="xs:string"/>
                    </xs:sequence></xs:complexType>
                  </xs:element>
                </xs:schema>
                """);
        var output = temp.resolve("generated");
        var messages = new StringWriter();
        var writer = new PrintWriter(messages, true);
        int status = new CommandLine(new EsqlMapStructCommand()).setOut(writer).setErr(writer)
                .execute("--split-flow", "--input", input.toString(), "--source-xsd", source.toString(),
                        "--target-xsd", target.toString(), "--output", output.toString());

        assertEquals(2, status, messages::toString);
        var reportFile = output.resolve("flow-report.md");
        try (var files = Files.list(output)) {
            assertEquals(List.of(reportFile), files.toList());
        }
        var report = Files.readString(reportFile);
        assertTrue(report.contains("Маппер не сгенерирован."), report);
        assertCandidate(report, "5:5", "IF CARDINALITY(series.Reading[]) = 0 THEN");
        assertCandidate(report, "10:7", "REPEAT");
        assertCandidate(report, "11:9", "SET OutputRoot.XMLNSC.Summary.Latest = series.Reading[pos];");
        assertCandidate(report, "13:7", "UNTIL pos > total\n      END REPEAT;");
        assertTrue(report.contains("### CANDIDATE · 16:5"), report);
    }

    private static void assertCandidate(String report, String position, String statement) {
        var heading = "STRUCTURE_CANDIDATE · " + position + "\n";
        assertTrue(Arrays.stream(report.split("\n### "))
                .anyMatch(entry -> entry.startsWith(heading) && entry.contains("\n" + statement + "\n")), report);
    }
}
