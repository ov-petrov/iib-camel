package ru.petrovov.iib_camel.converter.esql.mapping;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static ru.petrovov.iib_camel.converter.esql.mapping.EsqlXsdMapStructEndToEndTest.example;
import static ru.petrovov.iib_camel.converter.esql.mapping.EsqlXsdMapStructEndToEndTest.generate;

class EsqlLoopCoalesceTest {

    private static final String ESQL = """
        CREATE COMPUTE MODULE MakeLabels
          CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
            DECLARE shelf REFERENCE TO InputRoot.XMLNSC.Shelf;
            DECLARE skippedIndex INTEGER 0;
            FOR book AS shelf.Book[] DO
              CREATE LASTCHILD OF OutputRoot.XMLNSC.Print.Labels NAME 'Label';
              DECLARE dest REFERENCE TO OutputRoot.XMLNSC.Print.Labels.Label[<];
              SET dest.Key VALUE = book."Shelf-Key";
              SET dest.Text = book."Shelf-Key";
              SET dest.Text = book.Title;
              SET dest.Caption = COALESCE(book.Title, shelf.DefaultTitle, '');
              SET dest.Alias = COALESCE(book.Title, shelf.DefaultTitle);
              SET dest.Marker = SUBSTRING(TRIM(book."Shelf-Key") FROM 2 FOR 2);
              SET dest.Check = COALESCE(book."Shelf-Key", shelf.Book[skippedIndex].Title);
            END FOR;
            RETURN TRUE;
          END;
        END MODULE;
        """;

    private static final String SOURCE = """
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
          <xs:element name="Shelf"><xs:complexType><xs:sequence>
            <xs:element name="DefaultTitle" type="xs:string" minOccurs="0"/>
            <xs:element name="Book" maxOccurs="unbounded"><xs:complexType><xs:sequence>
              <xs:element name="Shelf-Key" type="xs:string"/>
              <xs:element name="Title" type="xs:string" minOccurs="0"/>
              <xs:element name="Ignored" type="xs:string" minOccurs="0"/>
            </xs:sequence></xs:complexType></xs:element>
          </xs:sequence></xs:complexType></xs:element>
        </xs:schema>
        """;

    private static final String TARGET = """
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
          <xs:element name="Print"><xs:complexType><xs:sequence>
            <xs:element name="Labels"><xs:complexType><xs:sequence>
              <xs:element name="Label" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                <xs:element name="Key" type="xs:string"/>
                <xs:element name="Text" type="xs:string" minOccurs="0"/>
                <xs:element name="Caption" type="xs:string"/>
                <xs:element name="Alias" type="xs:string" minOccurs="0"/>
                <xs:element name="Marker" type="xs:string"/>
                <xs:element name="Check" type="xs:string"/>
                <xs:element name="Ignored" type="xs:string" minOccurs="0"/>
              </xs:sequence></xs:complexType></xs:element>
            </xs:sequence></xs:complexType></xs:element>
          </xs:sequence></xs:complexType></xs:element>
        </xs:schema>
        """;

    @Test
    void mapsPropertiesAndEvaluatesOnlyTheNeededFallbacksForEachRow(@TempDir Path temp) throws Exception {
        var mapping = new EsqlXsdMapStructEndToEndTest();
        mapping.temporary = temp;
        var generation = mapping.stageSources(ESQL, SOURCE, TARGET);
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapper.java"));
        assertTrue(java.contains("Mapping(target = \"key\", source = \"shelfKey\")"), java);
        assertTrue(java.contains("Mapping(target = \"text\", source = \"title\")"), java);
        assertTrue(java.contains("Mapping(target = \"caption\", source = \".\", qualifiedByName = "), java);
        assertTrue(java.contains("@org.mapstruct.Named("), java);
        assertTrue(java.contains("@org.mapstruct.Context "), java);
        mapping.assertGeneratedMapping(generation, false, List.of(
            example("""
                <Shelf>
                  <DefaultTitle>fallback</DefaultTitle>
                  <Book><Shelf-Key> A23 </Shelf-Key><Title>blue</Title><Ignored>skip</Ignored></Book>
                  <Book><Shelf-Key>B4</Shelf-Key><Title/></Book>
                  <Book><Shelf-Key>C</Shelf-Key></Book>
                </Shelf>
                """, """
                <Print><Labels>
                  <Label><Key> A23 </Key><Text>blue</Text><Caption>blue</Caption><Alias>blue</Alias>
                    <Marker>23</Marker><Check> A23 </Check></Label>
                  <Label><Key>B4</Key><Text/><Caption/><Alias/><Marker>4</Marker><Check>B4</Check></Label>
                  <Label><Key>C</Key><Caption>fallback</Caption><Alias>fallback</Alias><Marker/><Check>C</Check></Label>
                </Labels></Print>
                """),
            example("<Shelf><Book><Shelf-Key>D12</Shelf-Key></Book></Shelf>", """
                <Print><Labels><Label>
                  <Key>D12</Key><Caption/><Marker>12</Marker><Check>D12</Check>
                </Label></Labels></Print>
                """)));
    }

    @Test
    void doesNotMoveTheLastSelectorFromTheContainerOntoTheList(@TempDir Path temp) throws Exception {
        var mapping = new EsqlXsdMapStructEndToEndTest();
        mapping.temporary = temp;
        var generation = mapping.stageSources(ESQL.replace("Labels.Label[<]", "Labels[<].Label"), SOURCE, TARGET);
        var result = generate(generation, "--split-flow");
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertTrue(result.diagnostics().contains("Index on a singleton"), result.diagnostics());
        assertFalse(Files.exists(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapper.java")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"COALESCE(book.Title)", "COALESCE(book.Title,)", "SUBSTRING(book.Title FROM 1 FOR -2)"})
    void rejectsMalformedTextExpressions(String expression) {
        var invalid = ESQL.replace("COALESCE(book.Title, shelf.DefaultTitle, '')", expression);
        assertThrows(IllegalArgumentException.class, () -> EsqlLoopParser.parse(invalid));
    }
}
