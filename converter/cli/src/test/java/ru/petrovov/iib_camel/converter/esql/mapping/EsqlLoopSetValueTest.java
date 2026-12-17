package ru.petrovov.iib_camel.converter.esql.mapping;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.petrovov.iib_camel.converter.esql.mapping.EsqlXsdMapStructEndToEndTest.example;
import static ru.petrovov.iib_camel.converter.esql.mapping.EsqlXsdMapStructEndToEndTest.generate;

class EsqlLoopSetValueTest {

    private static final String ESQL = """
            CREATE COMPUTE MODULE MakeCards
              CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                FOR src AS InputRoot.XMLNSC.Page.Group.Item[] DO
                  CREATE LASTCHILD OF OutputRoot.XMLNSC.Print NAME 'Card';
                  DECLARE dest REFERENCE TO OutputRoot.XMLNSC.Print.Card[<];
                  SET dest.Caption = 'old';
                  SET dest.Details.Label = 'old';
                  SET dest.Caption %s;
                  SET dest.Details.Label %s;
                END FOR;
                RETURN TRUE;
              END;
            END MODULE;
            """;

    private static final String SOURCE = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="Page"><xs:complexType><xs:sequence>
                <xs:element name="Group" minOccurs="0"><xs:complexType><xs:sequence>
                  <xs:element name="Item" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                    <xs:element name="Caption" type="xs:string"%s/>
                    <xs:element name="Extra" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Label" type="xs:string"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:sequence></xs:complexType></xs:element>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;

    private static final String OPTIONAL_CAPTION = SOURCE.formatted(" minOccurs=\"0\"");

    private static final String TARGET = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="Print"><xs:complexType><xs:sequence>
                <xs:element name="Card" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                  <xs:element name="Caption" type="xs:string" minOccurs="0"/>
                  <xs:element name="Details"><xs:complexType><xs:sequence>
                    <xs:element name="Label" type="xs:string" minOccurs="0"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:sequence></xs:complexType></xs:element>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsNullableValueAssignmentsInBothRowPaths(boolean direct, @TempDir Path temp) throws Exception {
        var mapping = mapping(temp);
        var esql = direct ? ESQL.replace("SET dest.Details.Label = 'old';", "SET dest.Caption = src.Caption;")
                .formatted("VALUE = src.Caption", "= src.Extra.Label")
                : ESQL.formatted("= src.Caption", "VALUE = src.Extra.Label");
        var generation = mapping.stageSources(esql, OPTIONAL_CAPTION, TARGET);
        var result = generate(generation, "--split-flow");
        assertEquals(2, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        String expected = (direct ? "8:7" : "9:7");
        assertTrue(report.contains("ESQL " + expected) && report.contains("SET VALUE can evaluate to NULL"), report);
        try (var files = Files.list(generation.output())) {
            assertEquals(List.of("flow-diagnostics.md", "flow-report.md"),
                    files.map(file -> file.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void keepsPlainSetDeletionAndNonNullValueFallbackDistinct(@TempDir Path temp) throws Exception {
        var mapping = mapping(temp);
        var esql = ESQL.formatted("= src.Caption", "VALUE = COALESCE(src.Extra.Label, 'fallback')");
        var generation = mapping.stageSources(esql, OPTIONAL_CAPTION, TARGET);
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        mapping.assertGeneratedMapping(generation, false, List.of(example("""
                <Page><Group>
                  <Item/>
                  <Item><Caption/><Extra><Label/></Extra></Item>
                  <Item><Caption>new</Caption><Extra><Label>named</Label></Extra></Item>
                </Group></Page>
                """, """
                <Print>
                  <Card><Details><Label>fallback</Label></Details></Card>
                  <Card><Caption/><Details><Label/></Details></Card>
                  <Card><Caption>new</Caption><Details><Label>named</Label></Details></Card>
                </Print>
                """)));
    }

    @Test
    void keepsRequiredValueCopiesRelativeToAForRowDespiteOptionalAncestors(@TempDir Path temp) throws Exception {
        var mapping = mapping(temp);
        var esql = ESQL.formatted("VALUE = src.Caption", "= src.Extra.Label");
        var generation = mapping.stageSources(esql, SOURCE.formatted(""), TARGET);
        var result = generate(generation, "--split-flow", "--package", "ru.petrovov.iib_camel.loop_test");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var mapper = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/loop_test/EsqlMapper.java"));
        assertTrue(mapper.contains("Mapping(target = \"caption\", source = \"caption\")"), mapper);
        mapping.assertGeneratedMapping(generation, false, List.of(example("""
                <Page><Group>
                  <Item><Caption>  some text  </Caption></Item>
                  <Item><Caption/></Item>
                </Group></Page>
                """, """
                <Print>
                  <Card><Caption>  some text  </Caption><Details/></Card>
                  <Card><Caption/><Details/></Card>
                </Print>
                """)));
    }

    @Test
    void requiresTextEvenIfTheCoalesceFallbackCannotBeReached(@TempDir Path temp) throws Exception {
        var mapping = mapping(temp);
        var esql = ESQL.formatted("VALUE = COALESCE(src.Caption, 'fallback', 42)", "= src.Extra.Label");
        var generation = mapping.stageSources(esql, OPTIONAL_CAPTION, TARGET);
        var result = generate(generation, "--split-flow");
        assertEquals(2, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("Expected TEXT but found INTEGER"), report);
    }

    private static EsqlXsdMapStructEndToEndTest mapping(Path temp) {
        var mapping = new EsqlXsdMapStructEndToEndTest();
        mapping.temporary = temp;
        return mapping;
    }
}
