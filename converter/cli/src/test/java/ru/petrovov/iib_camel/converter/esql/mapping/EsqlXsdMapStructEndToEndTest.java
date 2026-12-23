package ru.petrovov.iib_camel.converter.esql.mapping;

import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.Mapper;
import org.mapstruct.ap.MappingProcessor;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import picocli.CommandLine;
import ru.petrovov.iib_camel.converter.cli.EsqlMapStructCommand;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.dom.DOMSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.SOAP;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.*;

class EsqlXsdMapStructEndToEndTest {

    private static final String FLOW = """
            BROKER SCHEMA example.palette
            CREATE COMPUTE MODULE PaletteRouting
                CREATE FUNCTION Main() RETURNS BOOLEAN
                BEGIN
                    DECLARE dst NAMESPACE 'urn:example:index';
                    SET OutputRoot.MQMD.Priority = 3;
                    CALL InspectSwatch();
                    IF EXISTS(InputRoot.SOAP.Body.Fault[]) THEN
                        IF InputRoot.SOAP.Body.Fault.faultcode = 'Server' THEN
                            PROPAGATE TO TERMINAL 'out2';
                        ELSE
                            PROPAGATE TO TERMINAL 'out3';
                        END IF;
                    END IF;
                    IF InputRoot.XMLNSC.Swatch.Details.Identifier = 'C7' THEN
                        SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Kind = 'featured';
                    ELSE
                        SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Kind = 'swatch';
                    END IF;
                    SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Key = InputRoot.XMLNSC.Swatch.Details.Identifier;
                    SET OutputRoot.XMLNSC.dst:Index.dst:Title = InputRoot.XMLNSC.Swatch.Title;
                    RETURN TRUE;
                END;
                CREATE PROCEDURE InspectSwatch() BEGIN
                    SET Environment.Inspected = TRUE;
                END;
            END MODULE;
            """;

    @TempDir
    Path temporary;

    @Test
    void mapsSoapWithGeneratedDtosInBothBranchesAndPreservesEmptyVersusAbsent() throws Exception {
        var generation = stage("soap");
        var result = generate(generation);
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, "soap", true, "day", "night", "absent");
    }

    @Test
    void mapsAnUnrelatedPlainXmlShapeWithTheSameCommand() throws Exception {
        var generation = stage("plain");
        var result = generate(generation);
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, "plain", false, "featured", "standard");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--split-flow", "--draft-mapper"})
    void mapsNestedPropertiesAndConditionalBranchesWithoutImplicitCopies(String mode) throws Exception {
        checkNestedMapping("map.esql", mode);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--split-flow", "--draft-mapper"})
    void executesProcedureAndNestedFunctionsCalledFromMain(String mode) throws Exception {
        checkNestedMapping("routines.esql", mode);
    }

    private void checkNestedMapping(String file, String mode) throws Exception {
        var generation = stageSources(fixtureText("nested/" + file),
                fixtureText("nested/source.xsd"), fixtureText("nested/target.xsd"));
        var result = mode.isEmpty() ? generate(generation) : generate(generation, mode);
        assertEquals(0, result.exitCode(), result.diagnostics());
        boolean draft = mode.equals("--draft-mapper");
        var name = draft ? "EsqlMapperDraft.java" : "EsqlMapper.java";
        var mapper = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/" + name));
        assertTrue(mapper.contains("@Mapping(target = \"meta.key\", source = \"info.code\")"), mapper);
        assertTrue(mapper.contains("@Mapping(target = \"meta.label\", source = \"info.title\")"), mapper);
        assertTrue(mapper.contains("@Mapping(target = \"meta.source\", constant = \"exhibit\")"), mapper);
        for (String method : List.of("mapMetaKind", "mapMetaCaption")) {
            assertTrue(mapper.contains("@Named(\"" + method + "\")"), mapper);
            assertTrue(mapper.contains("qualifiedByName = \"" + method + "\""), mapper);
        }
        assertFalse(mapper.contains("state.value"), mapper);
        assertFalse(mapper.contains("TODO"), mapper);
        var examples = new ArrayList<Example>();
        for (String scenario : List.of("featured", "standard", "absent", "empty")) {
            var prefix = "nested/" + scenario + "/";
            examples.add(new Example(fixture(prefix + "input.xml"), fixture(prefix + "expected.xml"), Map.of()));
        }
        if (file.equals("routines.esql")) {
            examples.add(example("<Item><Info><Code> B </Code><Title>1234567😀</Title></Info></Item>", """
                    <Result><Meta><Kind>extended</Kind><Key> B </Key><Label>1234567😀</Label>
                    <Source>exhibit</Source><Caption/></Meta></Result>
                    """));
        }
        if (draft) {
            assertDraftXml(generation, new QName("Item"), new QName("Result"), examples.toArray(Example[]::new));
        } else {
            assertGeneratedMapping(generation, false, examples);
        }
    }

    @Test
    void mapsNestedConstantsEvenWhenTheSourceOfASiblingIsAbsent() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE src REFERENCE TO InputRoot.XMLNSC.Item;
                  DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Result;
                  SET dst.Extra.Note = src.Optional.Text;
                  SET dst.Extra.Source = 'exhibit';
                  RETURN TRUE;
                END; END MODULE;
                """, fixtureText("nested/source.xsd"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Result"><xs:complexType><xs:sequence>
                    <xs:element name="Extra"><xs:complexType><xs:sequence>
                      <xs:element name="Note" type="xs:string" minOccurs="0"/>
                      <xs:element name="Source" type="xs:string"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """);
        var result = generate(generation);
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example(fixtureText("nested/absent/input.xml"),
                        "<Result><Extra><Source>exhibit</Source></Extra></Result>"),
                example(fixtureText("nested/featured/input.xml"),
                        "<Result><Extra><Note>note</Note><Source>exhibit</Source></Extra></Result>")));
    }

    @Test
    void preservesQuotedConstantsAndAnEmptyStringInGeneratedJava() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE dest REFERENCE TO OutputRoot.XMLNSC.Print;
                  SET dest.Id = InputRoot.XMLNSC.Paint.Code;
                  SET dest.Caption = 'Mira''s "Sky" \\ 3';
                  SET dest.Note = '';
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("Paint", "Code"), simpleDraftSchema("Print", "Id", "Caption", "Note"));
        var result = generate(generation);
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(example("<Paint><Code>X</Code></Paint>", """
                <Print><Id>X</Id><Caption>Mira's "Sky" \\ 3</Caption><Note/></Print>
                """)));
    }

    @Test
    void rejectsEsqlPathMissingFromTheInputSchema() throws Exception {
        var generation = stage("soap");
        var original = Files.readString(generation.esql());
        var changed = original.replace("sample.src:Code", "sample.src:Nonexistent");
        assertFalse(original.equals(changed));
        Files.writeString(generation.esql(), changed);

        var result = generate(generation);
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertTrue(result.diagnostics().contains("Nonexistent"), result::diagnostics);
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void rejectsBranchThatOmitsARequiredTargetField() throws Exception {
        var generation = stage("soap");
        var original = Files.readString(generation.esql());
        var changed = original.replace(
                "        ELSE\n            SET OutputRoot.XMLNSC.dst:Card.dst:Color = 'blue';\n", "");
        assertFalse(original.equals(changed));
        Files.writeString(generation.esql(), changed);

        var result = generate(generation);
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertTrue(result.diagnostics().contains("Required target XSD field"), result::diagnostics);
        assertTrue(result.diagnostics().contains("Color"), result::diagnostics);
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void rejectsPartialWriteIntoOptionalContainerWithRequiredChild() throws Exception {
        var generation = stage("plain");
        var target = Files.readString(generation.target()).replace(
                "<xs:element name=\"Meta\">", "<xs:element name=\"Meta\" minOccurs=\"0\">");
        Files.writeString(generation.target(), target);
        var original = Files.readString(generation.esql());
        var changed = original.replace(
                "        SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Key = InputRoot.XMLNSC.Swatch.Details.Identifier;\n",
                "");
        assertFalse(original.equals(changed));
        Files.writeString(generation.esql(), changed);

        var result = generate(generation);
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertTrue(result.diagnostics().contains("Required target XSD"), result::diagnostics);
        assertTrue(result.diagnostics().contains("Key"), result::diagnostics);
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void rejectsSchemaWithInvalidBuiltinType() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.source(), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Swatch" type="xs:Nonexistent"/>
                </xs:schema>
                """);

        var result = generate(generation);
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertFalse(result.diagnostics().isBlank());
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void requiresAnExplicitRootForAmbiguousSourceSchema() throws Exception {
        var generation = stage("plain");
        var source = Files.readString(generation.source()).replace("</xs:schema>",
                "  <xs:element name=\"Other\" type=\"xs:string\"/>\n</xs:schema>");
        Files.writeString(generation.source(), source);

        var ambiguous = generate(generation);
        assertEquals(2, ambiguous.exitCode(), ambiguous.diagnostics());
        assertTrue(ambiguous.diagnostics().contains("root"), ambiguous::diagnostics);
        assertFalse(Files.exists(generation.output()));

        var selected = generate(generation, "--source-root", "Swatch");
        assertEquals(0, selected.exitCode(), selected.diagnostics());
        assertGeneratedMapping(generation, "plain", false, "featured");
    }

    @Test
    void generatesExecutableMappingWithHelpersAfterEndModule() throws Exception {
        var generation = stage("plain");
        var source = FLOW.replace("""
                    CREATE PROCEDURE InspectSwatch() BEGIN
                        SET Environment.Inspected = TRUE;
                    END;
                END MODULE;
                """, """
                END MODULE;
                CREATE PROCEDURE InspectSwatch() BEGIN
                  CALL TouchStatus();
                  RETURN;
                END;
                CREATE FUNCTION TouchStatus() RETURNS BOOLEAN RETURN TRUE;
                """);
        assertTrue(source.contains("END MODULE;\nCREATE PROCEDURE InspectSwatch()"));
        Files.writeString(generation.esql(), source);
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("InspectSwatch объявлена в 25:1"), report);
        assertTrue(report.contains("TouchStatus объявлена в 29:1"), report);
        assertTrue(report.contains("область схемы"), report);
        assertGeneratedMapping(generation, "plain", false, "featured", "standard");
    }

    @Test
    void separatesNestedExitsAndHeaderOperationsWithoutChangingEitherMappingBranch() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), FLOW.replace("\n", "\r\n"));

        var strict = generate(generation);
        assertEquals(2, strict.exitCode(), strict.diagnostics());
        assertFalse(Files.exists(generation.output()));

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("OutputRoot.MQMD.Priority"), report);
        assertTrue(report.contains("CALL InspectSwatch()"), report);
        assertTrue(report.contains("RETURN TRUE"), report);
        assertTrue(report.contains("RETURN · 22:9"), report);
        assertTrue(report.contains("Неявный выход через терминал `out`"), report);
        assertTrue(report.contains("ROUTINE · 24:5"), report);
        var server = report.indexOf("10:17");
        var other = report.indexOf("12:17");
        assertTrue(server >= 0 && other > server, report);
        var firstExit = report.substring(server, other);
        var secondExit = report.substring(other);
        assertTrue(firstExit.contains("PROPAGATE TO TERMINAL 'out2'"), report);
        assertTrue(firstExit.contains("EXISTS(InputRoot.SOAP.Body.Fault[])"), report);
        assertTrue(firstExit.contains("InputRoot.SOAP.Body.Fault.faultcode = 'Server'"), report);
        assertTrue(secondExit.contains("PROPAGATE TO TERMINAL 'out3'"), report);
        assertTrue(secondExit.contains("EXISTS(InputRoot.SOAP.Body.Fault[])"), report);
        assertTrue(secondExit.contains("NOT TRUE (InputRoot.SOAP.Body.Fault.faultcode = 'Server')"), report);
        assertGeneratedMapping(generation, "plain", false, "featured", "standard");

        var repeated = generate(generation, "--split-flow");
        assertEquals(2, repeated.exitCode(), repeated.diagnostics());
        assertEquals(report, Files.readString(generation.output().resolve("flow-report.md")));
    }

    @Test
    void rejectsSplitFlowInManualBindingsMode() throws Exception {
        var generation = stage("plain");
        var diagnostics = new StringWriter();
        var command = new CommandLine(new EsqlMapStructCommand()).setErr(new PrintWriter(diagnostics));
        int code = command.execute("--split-flow", "--input", generation.esql().toString(),
                "--bindings", temporary.resolve("unused.properties").toString(),
                "--output", generation.output().toString());
        assertEquals(2, code);
        assertTrue(diagnostics.toString().contains("--bindings"), diagnostics::toString);
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void reportsExitsWithoutInventingAnEmptyMapper() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), """
                CREATE COMPUTE MODULE Dispatch
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        PROPAGATE TO TERMINAL 'out4';
                        RETURN FALSE;
                    END;
                END MODULE;
                """);

        var report = assertReportOnly(generation);
        assertTrue(report.contains("PROPAGATE TO TERMINAL 'out4'"), report);
        assertTrue(report.contains("RETURN FALSE"), report);
        assertTrue(report.contains("Неявного выхода через терминал `out` нет"), report);
    }

    @Test
    void doesNotMergeTwoDifferentPayloadsAcrossAConditionalExit() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), FLOW.replace("RETURN TRUE;", """
                IF InputRoot.XMLNSC.Swatch.Title = 'Violet' THEN
                    PROPAGATE TO TERMINAL 'out4';
                END IF;
                SET OutputRoot.XMLNSC.dst:Index.dst:Title = 'new';
                RETURN TRUE;
                """));

        var report = assertReportOnly(generation);
        assertTrue(report.contains("InputRoot.XMLNSC.Swatch.Title = 'Violet'"), report);
        assertTrue(report.contains("PROPAGATE TO TERMINAL 'out4'"), report);
    }

    @Test
    void keepsManualFindingsWhenSchemaBindingFails() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), FLOW.replace("Swatch.Title", "Swatch.Unknown"));

        var report = assertReportOnly(generation);
        assertTrue(report.contains("Unknown"), report);
        assertTrue(report.contains("21:9"), report);
        assertTrue(report.contains("PROPAGATE TO TERMINAL 'out2'"), report);
    }

    @Test
    void preservesAbsentAndEmptyContainersWhileCopyingAnOptionalSubtree() throws Exception {
        var schema = """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="%s"><xs:complexType><xs:sequence>
                    <xs:element name="%s" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Year" type="xs:string" minOccurs="0"/>
                      <xs:element name="City" type="xs:string" minOccurs="0"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
        var generation = stageSources("""
                CREATE COMPUTE MODULE SaveRecord
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        SET OutputRoot.XMLNSC.Archive.Entry = InputRoot.XMLNSC.Library.Record;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, schema.formatted("Library", "Record"), schema.formatted("Archive", "Entry"));

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Library/>", "<Archive/>"),
                example("<Library><Record/></Library>", "<Archive><Entry/></Archive>"),
                example("<Library><Record><Year/><City>Oslo</City></Record></Library>",
                        "<Archive><Entry><Year/><City>Oslo</City></Entry></Archive>")));
    }

    @Test
    void mapsRepeatedRowsInOrderAndDoesNotCreateAnEmptyOptionalTargetContainer() throws Exception {
        var generation = stageSources(
                """
                CREATE COMPUTE MODULE BuildCatalog
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE palette REFERENCE TO InputRoot.XMLNSC.Palette;
                        SET OutputRoot.XMLNSC.Catalog.Title = 'palette';
                        FOR tint AS palette."Swatch-Set".Swatch[] DO
                            CREATE LASTCHILD OF OutputRoot.XMLNSC.Catalog.Labels NAME 'Label';
                            DECLARE lastLabel REFERENCE TO OutputRoot.XMLNSC.Catalog.Labels.Label[<];
                            SET lastLabel.Text = tint.Text;
                        END FOR;
                        RETURN TRUE;
                    END;
                END MODULE;
                """,
                """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Palette"><xs:complexType><xs:sequence>
                    <xs:element name="Swatch-Set" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Swatch" minOccurs="0" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                        <xs:element name="Text" type="xs:string"/>
                      </xs:sequence></xs:complexType></xs:element>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """,
                """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Catalog"><xs:complexType><xs:sequence>
                    <xs:element name="Title" type="xs:string"/>
                    <xs:element name="Labels" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Label" minOccurs="0" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                        <xs:element name="Text" type="xs:string"/>
                      </xs:sequence></xs:complexType></xs:element>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """);
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Palette/>", "<Catalog><Title>palette</Title></Catalog>"),
                example("<Palette><Swatch-Set/></Palette>", "<Catalog><Title>palette</Title></Catalog>"),
                example("<Palette><Swatch-Set><Swatch><Text>amber</Text></Swatch></Swatch-Set></Palette>",
                        "<Catalog><Title>palette</Title><Labels><Label><Text>amber</Text></Label></Labels></Catalog>"),
                example("""
                        <Palette><Swatch-Set>
                          <Swatch><Text>plum</Text></Swatch>
                          <Swatch><Text>lime</Text></Swatch>
                        </Swatch-Set></Palette>
                        """, """
                        <Catalog><Title>palette</Title><Labels>
                          <Label><Text>plum</Text></Label>
                          <Label><Text>lime</Text></Label>
                        </Labels></Catalog>
                        """)));
    }

    @Test
    void mapsEmptySingleAndMultipleValuesWithCardinalityAndRepeat() throws Exception {
        var generation = stageSources("""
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
                                IF pos = 1 THEN
                                    SET OutputRoot.XMLNSC.Summary.First = series.Reading[pos];
                                END IF;
                                SET pos = pos + 1;
                            UNTIL pos > total
                            END REPEAT;
                        END IF;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Series/>", "<Summary><Latest>empty</Latest></Summary>"),
                example("<Series><Reading>7</Reading></Series>",
                        "<Summary><Latest>7</Latest><First>7</First></Summary>"),
                example("<Series><Reading>7</Reading><Reading>3</Reading><Reading>9</Reading></Series>",
                        "<Summary><Latest>9</Latest><First>7</First></Summary>")));
    }

    @Test
    void runsRepeatBodyBeforeCheckingAnInitiallyTrueUntilCondition() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE RepeatCheck
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE series REFERENCE TO InputRoot.XMLNSC.Series;
                        DECLARE pos INTEGER 2;
                        DECLARE total INTEGER 1;
                        REPEAT
                            SET OutputRoot.XMLNSC.Summary.Latest = series.Reading[pos];
                            SET pos = pos + 1;
                        UNTIL pos > total
                        END REPEAT;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Series><Reading>7</Reading><Reading>3</Reading><Reading>9</Reading></Series>",
                        "<Summary><Latest>3</Latest></Summary>")));
    }

    @Test
    void keepsFirstAndLastSelectorsOnTheNamedLevel() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE SelectCell
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        REPEAT
                            SET OutputRoot.XMLNSC.Summary.Latest = InputRoot.XMLNSC.Grid.Row[<].Cell[1];
                            SET OutputRoot.XMLNSC.Summary.First = InputRoot.XMLNSC.Grid.Row[1].Cell[<];
                        UNTIL 1 = 1
                        END REPEAT;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Grid"><xs:complexType><xs:sequence>
                    <xs:element name="Row" maxOccurs="unbounded"><xs:complexType><xs:sequence>
                      <xs:element name="Cell" type="xs:string" maxOccurs="unbounded"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """, summarySchema());
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(example("""
                <Grid>
                  <Row><Cell>north-west</Cell><Cell>north-east</Cell></Row>
                  <Row><Cell>south-west</Cell><Cell>south-east</Cell></Row>
                </Grid>
                """, "<Summary><Latest>south-west</Latest><First>north-east</First></Summary>")));
    }

    @Test
    void refusesLiteralZeroIndexWithoutWritingJava() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE InvalidIndex
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        REPEAT
                            SET OutputRoot.XMLNSC.Summary.Latest = InputRoot.XMLNSC.Series.Reading[0];
                        UNTIL 1 = 1
                        END REPEAT;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());
        assertTrue(assertReportOnly(generation).contains("one-based index"));
    }

    @Test
    void keepsRepeatingWhenUntilIsUnknown() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE NullableUntil
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE pos INTEGER 1;
                        DECLARE stopAt INTEGER NULL;
                        REPEAT
                            SET OutputRoot.XMLNSC.Summary.Latest = InputRoot.XMLNSC.Series.Reading[pos];
                            IF pos = 2 THEN
                                SET stopAt = pos;
                            END IF;
                            SET pos = pos + 1;
                        UNTIL stopAt > 1
                        END REPEAT;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(example("""
                <Series><Reading>first</Reading><Reading>second</Reading><Reading>third</Reading></Series>
                """, "<Summary><Latest>second</Latest></Summary>")));
    }

    private static String readingSchema() {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Series"><xs:complexType><xs:sequence>
                    <xs:element name="Reading" type="xs:string" minOccurs="0" maxOccurs="unbounded"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
    }

    private static String summarySchema() {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Summary"><xs:complexType><xs:sequence>
                    <xs:element name="Latest" type="xs:string"/>
                    <xs:element name="First" type="xs:string" minOccurs="0"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
    }

    @Test
    void initializesCharacterLocalsFromXmlAndEnvironmentAndUpdatesThemInBothBranches() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE SelectCaption
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE selected CHARACTER;
                        DECLARE caption CHARACTER InputRoot.XMLNSC.Card.Label;
                        DECLARE supplied CHARACTER Environment.Options.Label;
                        IF caption = '' THEN
                            SET selected = 'blank';
                        ELSE
                            SET selected = COALESCE(caption, 'missing');
                        END IF;
                        SET OutputRoot.XMLNSC.Summary.Latest = selected;
                        IF selected = 'missing' THEN
                            SET OutputRoot.XMLNSC.Summary.First = supplied;
                        ELSE
                            SET OutputRoot.XMLNSC.Summary.First = caption;
                        END IF;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, cardSchema(), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Card><Label>mint</Label></Card>",
                        "<Summary><Latest>mint</Latest><First>mint</First></Summary>"),
                example("<Card/>", "<Summary><Latest>missing</Latest></Summary>"),
                example("<Card><Label/></Card>", "<Summary><Latest>blank</Latest><First/></Summary>"),
                new Example(parseXml("<Card/>"), parseXml("<Summary><Latest>missing</Latest><First>seed</First></Summary>"),
                        Map.of("Options.Label", "seed"))));
    }

    @Test
    void startsWithNullOnEachMappingAndExplicitNullClearsAFormerOutputValue() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE RememberCaption
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE memo CHARACTER;
                        SET OutputRoot.XMLNSC.Summary.Latest = COALESCE(memo, 'fresh');
                        SET OutputRoot.XMLNSC.Summary.First = 'initial';
                        SET memo = InputRoot.XMLNSC.Card.Label;
                        IF memo = 'skip' THEN
                            SET memo = NULL;
                        END IF;
                        SET OutputRoot.XMLNSC.Summary.First = memo;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, cardSchema(), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Card><Label>lime</Label></Card>",
                        "<Summary><Latest>fresh</Latest><First>lime</First></Summary>"),
                example("<Card><Label>skip</Label></Card>", "<Summary><Latest>fresh</Latest></Summary>"),
                example("<Card><Label/></Card>", "<Summary><Latest>fresh</Latest><First/></Summary>"),
                example("<Card/>", "<Summary><Latest>fresh</Latest></Summary>")));
    }

    @Test
    void keepsCharacterAndIntegerLocalsAcrossLoopIterationsButNotAcrossMessages() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE CollectReadingLabels
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE lastLabel CHARACTER 'none';
                        DECLARE seen INTEGER 0;
                        FOR item AS InputRoot.XMLNSC.Series.Reading[] DO
                            IF seen = 0 THEN
                                SET OutputRoot.XMLNSC.Summary.First = item;
                            END IF;
                            SET lastLabel = item;
                            SET seen = seen + 1;
                        END FOR;
                        SET OutputRoot.XMLNSC.Summary.Latest = lastLabel;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Series><Reading>mint</Reading><Reading>lime</Reading></Series>",
                        "<Summary><Latest>lime</Latest><First>mint</First></Summary>"),
                example("<Series/>", "<Summary><Latest>none</Latest></Summary>"),
                example("<Series><Reading/></Series>", "<Summary><Latest/><First/></Summary>")));
    }

    @Test
    void reportsAnUnsupportedFunctionInACharacterInitializerAndDoesNotGenerateAMapper() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE ChooseCaption
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE label CHARACTER ResolveCaption();
                        SET OutputRoot.XMLNSC.Summary.Latest = COALESCE(label, 'fallback');
                        RETURN TRUE;
                    END;
                END MODULE;
            CREATE FUNCTION ResolveCaption() RETURNS CHARACTER RETURN Unsupported('computed');
                """, cardSchema(), summarySchema());

        var report = assertReportOnly(generation);
        assertTrue(report.contains("ResolveCaption"), report);
        assertTrue(report.contains("UNSAFE · 4:"), report);
    }

    private static String cardSchema() {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Card"><xs:complexType><xs:sequence>
                    <xs:element name="Label" type="xs:string" minOccurs="0"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
    }

    @Test
    void keepsEnvironmentWritesAcrossIterationsAndReadsThemAfterTheLoop() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE StageReadings
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE work REFERENCE TO Environment;
                        CREATE FIELD Environment.Stage AS work;
                        SET work.Label = 'empty';
                        FOR item AS InputRoot.XMLNSC.Series.Reading[] DO
                            IF Environment.Stage.Label = 'empty' THEN
                                SET work.Initial = item;
                            END IF;
                            SET Environment.Stage.Label = item;
                        END FOR;
                        SET OutputRoot.XMLNSC.Summary.Latest = work.Label;
                        SET OutputRoot.XMLNSC.Summary.First = Environment.Stage.Initial;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, readingSchema(), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Series><Reading>7</Reading><Reading>3</Reading><Reading>9</Reading></Series>",
                        "<Summary><Latest>9</Latest><First>7</First></Summary>"),
                example("<Series/>", "<Summary><Latest>empty</Latest></Summary>"),
                example("<Series><Reading>5</Reading></Series>",
                        "<Summary><Latest>5</Latest><First>5</First></Summary>")));
    }

    @Test
    void readsAndOverwritesTheSameEnvironmentLeafByPathAndByReference() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE StageLabels
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE work REFERENCE TO Environment.Stage;
                        CREATE FIELD Environment.Stage AS work;
                        SET work.Label = InputRoot.XMLNSC.Swatch.Title;
                        CREATE FIELD Environment.Stage;
                        CREATE FIELD work.Label;
                        SET OutputRoot.XMLNSC.Summary.First = Environment.Stage.Label;
                        SET Environment.Stage.Label = InputRoot.XMLNSC.Swatch.Details.Identifier;
                        SET OutputRoot.XMLNSC.Summary.Latest = COALESCE(work.Label, 'missing');
                        RETURN TRUE;
                    END;
                END MODULE;
                """, fixtureText("plain/source.xsd"), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                example("<Swatch><Title>amber</Title><Details><Identifier>B2</Identifier></Details></Swatch>",
                        "<Summary><Latest>B2</Latest><First>amber</First></Summary>"),
                example("<Swatch><Title/><Details><Identifier>D4</Identifier></Details></Swatch>",
                        "<Summary><Latest>D4</Latest><First/></Summary>")));
    }

    @Test
    void isolatesConditionalEnvironmentWritesBetweenMessagesAndPreservesAnImmutableSeed() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE StageChoices
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        CREATE FIELD Environment.Stage;
                        IF InputRoot.XMLNSC.Swatch.Details.Identifier = 'B2' THEN
                            SET Environment.Stage.Choice = InputRoot.XMLNSC.Swatch.Title;
                        END IF;
                        SET OutputRoot.XMLNSC.Summary.Latest = COALESCE(Environment.Stage.Choice, 'unset');
                        SET OutputRoot.XMLNSC.Summary.First = Environment.Stage.Choice;
                        RETURN TRUE;
                    END;
                END MODULE;
                """, fixtureText("plain/source.xsd"), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var first = parseXml("<Swatch><Title>lime</Title><Details><Identifier>B2</Identifier></Details></Swatch>");
        var next = parseXml("<Swatch><Title>plum</Title><Details><Identifier>C3</Identifier></Details></Swatch>");
        var seed = Map.of("Stage.Choice", "seed");
        assertGeneratedMapping(generation, false, List.of(
                new Example(first, parseXml("<Summary><Latest>lime</Latest><First>lime</First></Summary>"), seed),
                new Example(next, parseXml("<Summary><Latest>unset</Latest></Summary>"), Map.of()),
                new Example(next, parseXml("<Summary><Latest>seed</Latest><First>seed</First></Summary>"), seed)));
    }

    @Test
    void distinguishesEmptyEnvironmentValuesFromExplicitNullAfterAWrite() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE ClearLabel
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        CREATE FIELD Environment.Stage;
                        DECLARE work REFERENCE TO Environment.Stage;
                        SET Environment.Stage.Label = '';
                        SET OutputRoot.XMLNSC.Summary.First = work.Label;
                        SET work.Label = NULL;
                        SET OutputRoot.XMLNSC.Summary.Latest = COALESCE(Environment.Stage.Label, 'cleared');
                        RETURN TRUE;
                    END;
                END MODULE;
                """, fixtureText("plain/source.xsd"), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertGeneratedMapping(generation, false, List.of(
                new Example(fixture("plain/standard/input.xml"),
                        parseXml("<Summary><Latest>cleared</Latest><First/></Summary>"),
                        Map.of("Stage.Label", "prior"))));
    }

    @Test
    void givesCallerControlOverEnvironmentAndReadsThePreviouslyAssignedOutputThroughItsAlias() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), """
                CREATE COMPUTE MODULE ChooseLabel
                    CREATE FUNCTION Main() RETURNS BOOLEAN
                    BEGIN
                        DECLARE dst NAMESPACE 'urn:example:index';
                        SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Key = InputRoot.XMLNSC.Swatch.Details.Identifier;
                        DECLARE meta REFERENCE TO OutputRoot.XMLNSC.dst:Index.dst:Meta;
                        SET meta.dst:Kind = COALESCE(Environment.Options.Label, 'draft');
                        SET OutputRoot.XMLNSC.dst:Index.dst:Title = meta.dst:Kind;
                        RETURN TRUE;
                    END;
                END MODULE;
                """);

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var manifest = Files.readString(generation.output().resolve("mapping.properties"));
        assertTrue(manifest.contains("environment.0=Options.Label"), manifest);
        var input = fixture("plain/standard/input.xml");
        var expected = """
                <Index xmlns="urn:example:index">
                  <Meta><Kind>%1$s</Kind><Key>B9</Key></Meta>
                  <Title>%1$s</Title>
                </Index>
                """;
        assertGeneratedMapping(generation, false, List.of(
                new Example(input, parseXml(expected.formatted("draft")), Map.of()),
                new Example(input, parseXml(expected.formatted("live")), Map.of("Options.Label", "live")),
                new Example(input, parseXml(expected.formatted("")), Map.of("Options.Label", ""))));
    }

    @Test
    void projectsNormalMappingPastAnExceptionGuardWithAComputedReturn() throws Exception {
        var generation = stage("plain");
        var source = Files.readString(generation.esql());
        Files.writeString(generation.esql(), source.replace("RETURN TRUE;", "RETURN Environment.Route.Send;")
                .replaceFirst("(?m)^(\\s*)IF ", "$1IF EXISTS(InputRoot.SOAP.Body.Fault[]) THEN\n"
                        + "$1  THROW USER EXCEPTION VALUES('fault');\n$1END IF;\n$1IF "));
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("EXCEPTION"), report);
        assertTrue(report.contains("RETURN Environment.Route.Send;"), report);
        assertTrue(report.contains("только если выражение вернёт TRUE"), report);
        assertGeneratedMapping(generation, "plain", false, "standard", "featured");
    }

    @Test
    void leavesAnExplicitlyIncompleteReportForOpaqueExceptionHandlers() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), """
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE CONTINUE HANDLER FOR SQLSTATE LIKE 'U%' BEGIN
                    RESIGNAL;
                  END;
                  RETURN NULL;
                END;
                END MODULE;
                """);
        var report = assertReportOnly(generation);
        assertTrue(report.contains("CONTINUE HANDLER") && report.contains("RESIGNAL;"), report);
        assertTrue(report.contains("Условие не определено."), report);
        assertFalse(report.contains("Неявный выход через терминал"), report);
    }

    @Test
    void passesProcedureArgumentsAndCombinesRowFieldsWithScalarLookups() throws Exception {
        var esql = fixtureText("lookups/map.esql");
        var scalar = esql.substring(0, esql.indexOf("FOR chip")) + esql.substring(esql.indexOf("RETURN TRUE;"));
        var generation = stageSources(scalar,
                simpleDraftSchema("Paint", "Code", "Group"), simpleDraftSchema("Print", "Id", "Label", "Kind"));
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());

        var calls = new ArrayList<String>();
        InvocationHandler repository = (_, method, args) -> {
            calls.add(method.getName() + Arrays.toString(args));
            return switch (method.getName()) {
                case "lookup1" -> "A".equals(args[0]) ? "  warm  " : "";
                case "lookup2" -> " A ".equals(args[0]) ? Map.of("Caption", "") : null;
                case "lookup3" -> "cool".equals(args[1]) ? Map.of("Name", "blue") : Map.of();
                case "lookup4" -> "B".equals(args[0]);
                default -> throw new AssertionError(method.getName());
            };
        };
        assertGeneratedMapping(generation, false, List.of(
                example("<Paint><Code> A </Code><Group>earth</Group></Paint>",
                        "<Print><Id> A </Id><Label/><Kind>found</Kind></Print>"),
                example("<Paint><Code>B</Code><Group>cool</Group></Paint>",
                        "<Print><Id>B</Id><Label>blue</Label><Kind>found</Kind></Print>"),
                example("<Paint/>", "<Print><Label>neutral</Label><Kind>missing</Kind></Print>")), repository);
        assertEquals(List.of(
                "lookup1[A]", "lookup2[ A , primary]", "lookup3[warm, earth]",
                "lookup1[B]", "lookup2[B, primary]", "lookup3[neutral, cool]", "lookup4[B]",
                "lookup2[null, primary]"), calls);

        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("CALL FindShade"), report);
        assertTrue(report.contains("Map<String, String>"), report);
        assertTrue(report.contains("EXISTS (boolean)"), report);
        assertTrue(report.contains("CONTAINS(',' || Groups || ',', ',' || key2 || ',')"), report);
    }

    @Test
    void reusesScalarAndRowLookupsInTheFollowingLoop() throws Exception {
        var generation = stage("lookups");
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var mapper = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapper.java"));
        assertTrue(mapper.contains("Mapping(target = \"id\", source = \"input.code\")"), mapper);
        assertTrue(mapper.contains("Mapping(target = \"name\", source = \".\", qualifiedByName = "), mapper);

        var calls = new ArrayList<String>();
        assertGeneratedMapping(generation, false, List.of(
                example("""
                        <Paint><Code>B</Code><Group>cool</Group>
                          <Chip><Code>1</Code><Name/></Chip><Chip><Code>2</Code></Chip>
                        </Paint>
                        """, """
                        <Print><Id>B</Id><Label>blue</Label><Kind>found</Kind>
                          <Sample><Id>1</Id><Name/><Category>ice</Category></Sample>
                          <Sample><Id>2</Id><Name>blue</Name><Category>ice</Category></Sample>
                        </Print>
                        """),
                example("<Paint><Code>C</Code><Group>cool</Group></Paint>",
                        "<Print><Id>C</Id><Label>blue</Label><Kind>found</Kind></Print>"),
                example("<Paint><Code>D</Code><Group>other</Group><Chip><Code>3</Code></Chip></Paint>", """
                        <Print><Id>D</Id><Label>ice</Label><Kind>found</Kind>
                          <Sample><Id>3</Id><Name/><Category>ice</Category></Sample>
                        </Print>
                        """)),
                (_, method, args) -> {
                    calls.add(method.getName());
                    return switch (method.getName()) {
                        case "lookup1" -> " ice ";
                        case "lookup2" -> null;
                        case "lookup3" -> "cool".equals(args[1]) ? Map.of("Name", "blue") : null;
                        case "lookup4" -> true;
                        default -> throw new AssertionError(method.getName());
                    };
                });
        assertEquals(List.of("lookup1", "lookup2", "lookup3", "lookup4",
                "lookup1", "lookup2", "lookup3", "lookup4",
                "lookup1", "lookup2", "lookup3", "lookup4"), calls);
    }

    @Test
    void rejectsDatabaseAccessWithinTheLoopInsteadOfHoistingIt() throws Exception {
        var generation = stage("lookups");
        var esql = Files.readString(generation.esql()).replace("SET sample.Category = hint;",
                "SET sample.Category = THE(SELECT ITEM T.Name FROM Database.Labels AS T WHERE T.Id = chip.Code);");
        Files.writeString(generation.esql(), esql);
        var report = assertReportOnly(generation);
        assertTrue(report.contains("Database lookups inside or after a loop"), report);
    }

    @Test
    void rejectsManualProcedureWithAnOutputArgumentInsteadOfLosingItsWrites() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE dest REFERENCE TO OutputRoot.XMLNSC.Print;
                  SET dest.Id = InputRoot.XMLNSC.Paint.Code;
                  CALL Fill(dest);
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Fill(INOUT result REFERENCE) BEGIN
                  SET result.Label = 'draft';
                  PROPAGATE;
                END;
                END MODULE;
                """, simpleDraftSchema("Paint", "Code"), simpleDraftSchema("Print", "Id", "Label"));
        var report = assertReportOnly(generation);
        assertTrue(report.contains("CALL с выходным параметром"), report);
    }

    @Test
    void injectsReadOnlyHooksWithOrderedKeysAndKeepsLookupCallsInTheirBranches() throws Exception {
        var generation = stage("plain");
        Files.writeString(generation.esql(), """
                CREATE COMPUTE MODULE PaletteLookup
                  CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                    DECLARE dst NAMESPACE 'urn:example:index';
                    SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Key = InputRoot.XMLNSC.Swatch.Details.Identifier;
                    SET OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Kind = COALESCE(THE(
                      SELECT ITEM P."Category Name" FROM Database.Catalog.Palette AS P
                      WHERE P.Code = InputRoot.XMLNSC.Swatch.Details.Identifier AND P.Locale = Environment.Language
                    ), 'default');
                    IF InputRoot.XMLNSC.Swatch.Title = 'decorate' THEN
                      SET OutputRoot.XMLNSC.dst:Index.dst:Title = COALESCE(THE(
                        SELECT ITEM L.Caption FROM Database.Labels AS L
                        WHERE L.Code = OutputRoot.XMLNSC.dst:Index.dst:Meta.dst:Key
                      ), 'no caption');
                    ELSE
                      SET OutputRoot.XMLNSC.dst:Index.dst:Title = InputRoot.XMLNSC.Swatch.Title;
                    END IF;
                    RETURN TRUE;
                  END;
                END MODULE;
                """);

        var strict = generate(generation);
        assertEquals(2, strict.exitCode(), strict.diagnostics());
        assertFalse(Files.exists(generation.output()));

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        assertTrue(report.contains("EsqlMapperLookupRepository"), report);
        assertTrue(report.contains("### lookup1 · 5:"), report);
        assertTrue(report.contains("Database.Catalog.Palette") && report.contains("Category Name"), report);
        assertTrue(report.contains("key2: String, Locale") && report.contains("### lookup2"), report);

        var calls = new ArrayList<String>();
        InvocationHandler repository = (_, method, args) -> {
            calls.add(method.getName() + ":" + String.join("/", java.util.Arrays.copyOf(args, args.length, String[].class)));
            return switch (method.getName()) {
                case "lookup1" -> "A7".equals(args[0]) ? "bright" : null;
                case "lookup2" -> "A7".equals(args[0]) ? "Summer" : null;
                default -> throw new AssertionError(method.getName());
            };
        };
        assertGeneratedMapping(generation, false, List.of(
                lookupExample("A7", "decorate", "bright", "Summer", Map.of("Language", "en")),
                lookupExample("X9", "decorate", "default", "no caption", Map.of("Language", "")),
                lookupExample("B8", "plain", "default", "plain", Map.of())), repository);
        assertEquals(List.of("lookup1:A7/en", "lookup2:A7", "lookup1:X9/", "lookup2:X9"), calls);
    }

    @Test
    void tracesLookupThroughLocalAndEnvironmentIntoFinalXmlAndBranchChoice() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE ref REFERENCE TO Environment;
                  CREATE FIELD Environment.Scratch AS ref;
                  DECLARE caption CHARACTER THE(
                    SELECT ITEM R.Heading FROM Database.Catalog.Cards AS R
                    WHERE R.Code = InputRoot.XMLNSC.Swatch.Details.Identifier AND R.Region = 'west'
                  );
                  SET ref.Heading = caption;
                  IF caption = 'featured' THEN
                    SET OutputRoot.XMLNSC.Summary.Latest = 'picked';
                  ELSE
                    SET OutputRoot.XMLNSC.Summary.Latest = 'regular';
                  END IF;
                  SET OutputRoot.XMLNSC.Summary.First = THE(
                    SELECT ITEM T.Caption FROM Database.TempLabels AS T WHERE T.Code = 'temp'
                  );
                  SET OutputRoot.XMLNSC.Summary.First = Environment.Scratch.Heading;
                  RETURN TRUE;
                END; END MODULE;
                """, fixtureText("plain/source.xsd"), summarySchema());

        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var report = Files.readString(generation.output().resolve("flow-report.md"));
        String first = report.substring(report.indexOf("### lookup1"), report.indexOf("### lookup2"));
        assertTrue(first.contains("Database.Catalog.Cards") && first.contains("Результат: Heading"), first);
        assertTrue(first.contains("Code = key1 ← INPUT.XMLNSC.Swatch.Details.Identifier"), first);
        assertTrue(first.contains("Region = key2 ← 'west'"), first);
        assertTrue(first.contains("Значение может попасть в XML: /Summary/First"), first);
        assertTrue(first.contains("Влияет на выбор значения или наличие XML-поля: /Summary/Latest"), first);
        assertTrue(first.contains("Используется в условии IF: 9:"), first);
        String second = report.substring(report.indexOf("### lookup2"), report.indexOf("## Ссылки на БД"));
        assertTrue(second.contains("Связь с итоговым XML или условием в выделенном маппинге не установлена."), second);
        assertFalse(second.contains("/Summary/First"), second);

        var calls = new ArrayList<String>();
        InvocationHandler repository = (_, method, args) -> {
            calls.add(method.getName() + ":" + String.join("/", java.util.Arrays.copyOf(args, args.length,
                    String[].class)));
            return switch (method.getName()) {
                case "lookup1" -> "K1".equals(args[0]) ? "featured" : null;
                case "lookup2" -> "overwritten";
                default -> throw new AssertionError(method.getName());
            };
        };
        assertGeneratedMapping(generation, false, List.of(
                example("<Swatch><Title>t</Title><Details><Identifier>K1</Identifier></Details></Swatch>",
                        "<Summary><Latest>picked</Latest><First>featured</First></Summary>"),
                example("<Swatch><Title>t</Title><Details><Identifier>K2</Identifier></Details></Swatch>",
                        "<Summary><Latest>regular</Latest></Summary>")), repository);
        assertEquals(List.of("lookup1:K1/west", "lookup2:temp", "lookup1:K2/west", "lookup2:temp"), calls);
    }

    @Test
    void reportsTheImmediateRowRecipientWithoutGuessingFinalXmlForAnUnsupportedSelect() throws Exception {
        var generation = stage("plain");
        var source = Files.readString(generation.esql());
        Files.writeString(generation.esql(), source.replace("RETURN TRUE;", """
                DECLARE matches ROW;
                SET matches.Items[] = SELECT L.Caption AS Label FROM Database.Labels AS L WHERE L.Code = 'key';
                RETURN TRUE;
                """));
        var report = assertReportOnly(generation);
        assertTrue(report.contains("Database.Labels AS L WHERE L.Code = 'key'"), report);
        assertTrue(report.contains("Непосредственный получатель по исходному SET: matches.Items[]"), report);
        assertTrue(report.contains("назначение в итоговом XML не подтверждено"), report);
    }

    private static Example lookupExample(String key, String title, String kind, String outputTitle,
                                         Map<String, String> environment) throws Exception {
        return new Example(parseXml("""
                <Swatch><Title>%s</Title><Details><Identifier>%s</Identifier></Details></Swatch>
                """.formatted(title, key)), parseXml("""
                <Index xmlns="urn:example:index"><Meta><Kind>%s</Kind><Key>%s</Key></Meta><Title>%s</Title></Index>
                """.formatted(kind, key, outputTitle)), environment);
    }

    @Test
    void keepsMissingAndEmptyLookupResultsDistinctForOptionalXml() throws Exception {
        String schema = """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="%s"><xs:complexType><xs:sequence>
                    <xs:element name="%s" type="xs:string" minOccurs="0"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Card.Label = THE(
                    SELECT ITEM T.Label FROM Database.Labels AS T WHERE T.Code = InputRoot.XMLNSC.Swatch.Code
                  );
                  RETURN TRUE;
                END; END MODULE;
                """, schema.formatted("Swatch", "Code"), schema.formatted("Card", "Label"));
        var result = generate(generation, "--split-flow");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var calls = new ArrayList<>();
        InvocationHandler repository = (_, method, args) -> {
            calls.add(args[0]);
            return "empty".equals(args[0]) ? "" : null;
        };
        assertGeneratedMapping(generation, false, List.of(
                example("<Swatch/>", "<Card/>"),
                example("<Swatch><Code>missing</Code></Swatch>", "<Card/>"),
                example("<Swatch><Code>empty</Code></Swatch>", "<Card><Label/></Card>")), repository);
        assertEquals(List.of("missing", "empty"), calls);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SET OutputRoot.XMLNSC.dst:Index.dst:Title = (SELECT P.Caption FROM Database.Palette AS P);",
            "SET OutputRoot.XMLNSC.dst:Index.dst:Title = THE(SELECT ITEM P.Caption FROM Database.Palette AS P WHERE P.Code = 'x' OR P.Code = 'y');",
            "SET OutputRoot.XMLNSC.dst:Index.dst:Title = PASSTHRU('SELECT caption FROM palette');",
            "INSERT INTO Database.Palette (Code) VALUES ('x');",
            "UPDATE Database.Palette AS P SET P.Code = 'x';",
            "DELETE FROM Database.Palette AS P WHERE P.Code = 'x';"
    })
    void reportsDatabaseOperationsOutsideTheReadOnlyProfileWithoutInventingHooks(String operation) throws Exception {
        var generation = stage("plain");
        var source = Files.readString(generation.esql());
        Files.writeString(generation.esql(), source.replace("RETURN TRUE;", operation + "\nRETURN TRUE;"));
        var report = assertReportOnly(generation);
        assertTrue(report.contains("## Ссылки на БД в исходнике"), report);
        assertTrue(report.contains(operation.contains("PASSTHRU") ? "DB_MANUAL"
                : operation.startsWith("SET") ? "DB_REFERENCE" : "DB_WRITE"), report);
        assertFalse(report.contains("## Интерфейс справочников"), report);
    }

    @Test
    void generatesOptInDraftWithBoundAssignmentsAndTypedManualHooks() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE item REFERENCE TO InputRoot.XMLNSC.In;
                  CALL Prepare();
                  SET OutputRoot.XMLNSC.Out.Copied = item.Label;
                  IF item.Label = 'match' THEN
                    SET OutputRoot.XMLNSC.Out.Kind = 'primary';
                  ELSE
                    SET OutputRoot.XMLNSC.Out.Kind = 'standard';
                  END IF;
                  SET OutputRoot.XMLNSC.Out.Manual = Calculate(item.Label);
                  SET OutputRoot.XMLNSC.Out.UnknownPath = 'fixture-literal';
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("In", "Label"), simpleDraftSchema("Out", "Copied", "Kind", "Manual"));

        var strict = generate(generation, "--split-flow");
        assertEquals(2, strict.exitCode(), strict.diagnostics());
        assertFalse(Files.exists(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapper.java")));
        try (var files = Files.list(generation.output())) {
            for (var file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(generation.output());

        var draft = generate(generation, "--draft-mapper");
        assertEquals(0, draft.exitCode(), draft.diagnostics());
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        assertTrue(java.contains("// TODO ESQL 3:3 [CALL]"), java);
        assertTrue(java.contains("// TODO ESQL 10:3 [SET]"), java);
        assertTrue(java.contains("// TODO ESQL 11:3 [SET]"), java);
        assertTrue(java.contains("protected ru.petrovov.iib_camel.esql.generated.target.Out todo1("), java);
        assertTrue(java.contains("return null;"), java);
        assertFalse(java.contains("fixture-literal"), java);
        assertFalse(java.contains("Calculate("), java);
        verifyDraft(generation, "match", "match", "primary");
        verifyDraft(generation, "", "", "standard");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "IF InputRoot.XMLNSC.In.Label = 'branch' THEN SET OutputRoot.XMLNSC.Out.Kind = 'hidden'; RETURN TRUE; END IF;",
            "PROPAGATE TO TERMINAL 'side' DELETE NONE;"
    })
    void draftKeepsFollowingFieldsButDoesNotFlattenTheBranch(String boundary) throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Out.Copied = InputRoot.XMLNSC.In.Label;
                  %s
                  SET OutputRoot.XMLNSC.Out.Kind = 'later';
                  RETURN TRUE;
                END; END MODULE;
                """.formatted(boundary), simpleDraftSchema("In", "Label"), simpleDraftSchema("Out", "Copied", "Kind"));
        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        assertFalse(java.contains("\"hidden\""), java);
        assertTrue(java.contains("// TODO ESQL 3:3"), java);
        verifyDraft(generation, "keep", "keep", "later");
        if (boundary.startsWith("IF")) {
            Files.writeString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/StopMapper.java"), """
                    package ru.petrovov.iib_camel.esql.generated;

                    public final class StopMapper extends EsqlMapperDraftImpl {
                        @Override
                        protected boolean continueAfter1(ru.petrovov.iib_camel.esql.generated.source.In input, ru.petrovov.iib_camel.esql.generated.target.Out current) {
                            return !"branch".equals(input.getLabel());
                        }
                    }
                    """);
            verifyDraft(generation, "branch", "branch", null, "StopMapper", "mapDraft");
        }
    }

    @Test
    void draftDoesNotCombineFieldsAcrossAnExplicitDocumentReset() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Out.Copied = InputRoot.XMLNSC.In.Label;
                  SET OutputRoot.XMLNSC = NULL;
                  SET OutputRoot.XMLNSC.Out.Kind = 'later';
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("In", "Label"), simpleDraftSchema("Out", "Copied", "Kind"));
        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        verifyDraft(generation, "keep", "keep", null);
        verifyDraft(generation, "keep", null, "later", "EsqlMapperDraftImpl", "mapDraftPhase2");
    }

    @Test
    void draftKeepsStringNeighborsWhenAnXsdFieldIsOutsideTheScalarProfile() throws Exception {
        var target = simpleDraftSchema("Out", "Copied", "Kind").replace("</xs:sequence>",
                "<xs:element name=\"Count\" type=\"xs:int\"/></xs:sequence>");
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Out.Copied = InputRoot.XMLNSC.In.Label;
                  SET OutputRoot.XMLNSC.Out.Count = '1';
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("In", "Label"), target);
        var draft = generate(generation, "--draft-mapper");
        assertEquals(0, draft.exitCode(), draft.diagnostics());
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        assertTrue(java.contains("// TODO ESQL 3:3 [SET]"), java);
        assertFalse(java.contains("setCount("), java);
        verifyDraft(generation, "keep", "keep", null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void draftCopiesNestedXmlBetweenManualOperationsEvenAfterPassThrough(boolean withRouting) throws Exception {
        String routing = withRouting ? """
                  DECLARE flags REFERENCE TO Environment;
                  CREATE FIELD Environment.Flags AS flags;
                  CALL Prepare(flags);
                  SET OutputRoot.XMLNSC = InputRoot.XMLNSC;
                  PROPAGATE TO TERMINAL 'side';
                  DELETE FIELD OutputRoot.MQRFH2;
                  IF src."Art-Piece"."Display-Info"."Display-Name" = 'skip' THEN
                    RETURN FALSE;
                  END IF;
                """ : "";
        var generation = stageSources("""
                CREATE COMPUTE MODULE Gallery
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE original REFERENCE TO InputRoot.XMLNSC.Poster;
                  DECLARE src REFERENCE TO original.Info;
                %s  CREATE FIELD OutputRoot.XMLNSC.Card;
                  DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Card;
                  SET dst.Info.ArtPiece.DisplayInfo.DisplayName =
                      src."Art-Piece"."Display-Info"."Display-Name";
                  SET dst.Info.ArtPiece.DisplayInfo.Note = COALESCE(src."Art-Piece"."Display-Info".Note, LOWER('draft'));
                  SET dst.Info.ArtPiece.DisplayInfo.FrameCode =
                      src."Art-Piece"."Display-Info"."Frame-Code";
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Prepare(IN slot REFERENCE) BEGIN
                  SET slot.Checked = TRUE;
                END;
                END MODULE;
                """.formatted(routing),
                gallerySchema("Poster", "Art-Piece", "Display-Info", "Display-Name", "Frame-Code"),
                gallerySchema("Card", "ArtPiece", "DisplayInfo", "DisplayName", "FrameCode"));

        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertDraftXml(generation, new QName("Poster"), new QName("Card"),
                example("""
                        <Poster><Info><Art-Piece><Display-Info>
                          <Display-Name> Лето &amp; свет </Display-Name><Frame-Code>A42</Frame-Code>
                        </Display-Info></Art-Piece></Info></Poster>
                        """, """
                        <Card><Info><ArtPiece><DisplayInfo>
                          <DisplayName> Лето &amp; свет </DisplayName><FrameCode>A42</FrameCode>
                        </DisplayInfo></ArtPiece></Info></Card>
                        """),
                example("<Poster><Info><Art-Piece><Display-Info><Frame-Code/></Display-Info></Art-Piece></Info></Poster>",
                        "<Card><Info><ArtPiece><DisplayInfo><FrameCode/></DisplayInfo></ArtPiece></Info></Card>"),
                example("<Poster><Info/></Poster>", "<Card/>"));
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        for (String property : List.of("displayName", "frameCode")) {
            assertTrue(java.contains("@Mapping(target = \"" + property + "\", source = \"" + property + "\""), java);
        }
        assertTrue(java.contains("@Named(\"mapDisplayInfo\""), java);
        assertFalse(java.contains("@Mapping(target = \"info.artPiece.displayInfo."), java);
        int captionLine = withRouting ? 18 : 9;
        assertTrue(java.contains("// TODO ESQL " + captionLine + ":3 [SET]"), java);
        var report = Files.readString(generation.output().resolve("draft-report.md"));
        assertTrue(report.contains("Перенесено присваиваний XML: **2**"), report);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--split-flow", "--draft-mapper"})
    void removesAnAlreadyMappedXmlFieldOnPlainSetNull(String mode) throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Out.Label = InputRoot.XMLNSC.In.Label;
                  SET OutputRoot.XMLNSC.Out.Keep = InputRoot.XMLNSC.In.Label;
                  SET OutputRoot.XMLNSC.Out.Label = NULL;
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("In", "Label"), simpleDraftSchema("Out", "Label", "Keep"));

        var result = mode.isEmpty() ? generate(generation) : generate(generation, mode);
        assertEquals(0, result.exitCode(), result.diagnostics());
        var expected = example("<In><Label>seed</Label></In>", "<Out><Keep>seed</Keep></Out>");
        if (mode.equals("--draft-mapper")) {
            assertDraftXml(generation, new QName("In"), new QName("Out"), expected);
        } else {
            assertGeneratedMapping(generation, false, List.of(expected));
        }
    }

    @Test
    void draftDeletesNestedLeafWithoutDeletingOrCreatingItsParent() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Out.Group.Leaf = InputRoot.XMLNSC.In.Label;
                  SET OutputRoot.XMLNSC.Out.Group.Leaf = NULL;
                  RETURN TRUE;
                END; END MODULE;
                """, simpleDraftSchema("In", "Label"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="Out"><xs:complexType><xs:sequence>
                    <xs:element name="Group" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Leaf" type="xs:string" minOccurs="0"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """);

        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertDraftXml(generation, new QName("In"), new QName("Out"),
                example("<In><Label>seed</Label></In>", "<Out><Group/></Out>"),
                example("<In/>", "<Out/>"));
    }

    @Test
    void draftReportsOriginalColumnsForManualStatementsAfterAnExpandedCall() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE src REFERENCE TO InputRoot.XMLNSC.In;
                  DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Out;
                  CALL Fill(src, dst); SET dst.Label = Unsupported(src.Label);
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Fill(IN sample REFERENCE, INOUT result REFERENCE) BEGIN
                  SET result.Label = COALESCE(sample.Label, 'a long fallback');
                END;
                END MODULE;
                """, simpleDraftSchema("In", "Label"), simpleDraftSchema("Out", "Label"));

        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertDraftXml(generation, new QName("In"), new QName("Out"),
                example("<In/>", "<Out><Label>a long fallback</Label></Out>"));
        var report = Files.readString(generation.output().resolve("draft-report.md"));
        assertTrue(report.contains("4:24 · SET · `todo1`"), report);
    }

    @Test
    void draftBindsUniqueLocalPathsInQualifiedSchemasWithoutIgnoringExplicitWrongNamespaces() throws Exception {
        String schema = """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" targetNamespace="%1$s"
                           xmlns:g="%1$s" elementFormDefault="qualified">
                  <xs:simpleType name="Caption">
                    <xs:restriction base="xs:string"><xs:maxLength value="20"/></xs:restriction>
                  </xs:simpleType>
                  <xs:element name="%2$s"><xs:complexType><xs:sequence>
                    <xs:element name="Details"><xs:complexType><xs:sequence>
                      <xs:element name="Title" type="g:Caption"/>
                      <xs:element name="Weight" type="xs:decimal" minOccurs="0"/>
                      <xs:element name="Ignored" type="xs:string" minOccurs="0"/>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """;
        var generation = stageSources("""
                CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE wrong NAMESPACE 'urn:other';
                  DECLARE origin REFERENCE TO InputRoot.XMLNSC.Poster.Details;
                  DECLARE dest REFERENCE TO OutputRoot.XMLNSC.Card;
                  SET dest.Details.Title = origin.Title;
                  SET dest.Details.Ignored = origin.wrong:Title;
                  SET dest.Details.Weight = origin.Weight;
                  RETURN TRUE;
                END; END MODULE;
                """, schema.formatted("urn:poster", "Poster"), schema.formatted("urn:card", "Card"));
        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertDraftXml(generation, new QName("urn:poster", "Poster"), new QName("urn:card", "Card"),
                example("""
                        <Poster xmlns="urn:poster"><Details><Title>Dusk</Title><Weight>1.25</Weight></Details></Poster>
                        """, """
                        <Card xmlns="urn:card"><Details><Title>Dusk</Title><Weight>1.25</Weight></Details></Card>
                        """));
        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        assertTrue(java.contains("// TODO ESQL 6:3 [SET]"), java);
    }

    void assertDraftXml(Generation generation, QName source, QName targetName, Example... examples)
            throws Exception {
        try (var loader = compile(generation.output())) {
            var inputType = loader.loadClass("ru.petrovov.iib_camel.esql.generated.source." + source.getLocalPart());
            var outputType = loader.loadClass("ru.petrovov.iib_camel.esql.generated.target." + targetName.getLocalPart());
            var type = loader.loadClass("ru.petrovov.iib_camel.esql.generated.EsqlMapperDraftImpl");
            var mapper = type.getConstructor().newInstance();
            var map = type.getMethod("mapDraft", inputType);
            var jaxb = JAXBContext.newInstance(inputType, outputType);
            var unmarshaller = jaxb.createUnmarshaller();
            unmarshaller.setSchema(schema(generation.source()));
            var marshaller = jaxb.createMarshaller();
            marshaller.setSchema(schema(generation.target()));
            for (var pair : examples) {
                var value = unmarshaller.unmarshal(new DOMSource(pair.input()), inputType);
                assertEquals(source, value.getName());
                var mapped = map.invoke(mapper, value.getValue());
                var target = new DOMResult();
                marshaller.marshal(element(targetName, outputType, mapped), target);
                assertXml(pair.expected(), (Document) target.getNode());
            }
        }
    }

    @Test
    void draftUsesNamedDtoMethodsAndPreservesNestedXmlAcrossManualRegions() throws Exception {
        var generation = stageSources("""
                CREATE COMPUTE MODULE Gallery CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE original REFERENCE TO InputRoot.XMLNSC.Exhibit;
                  DECLARE result REFERENCE TO OutputRoot.XMLNSC.CatalogEntry;
                  SET result.Panel.Presentation.Credit.Caption = original.Panel.Presentation.Credit."Display-Text";
                  SET result.Panel.Presentation.Credit.Role = original.Panel.Presentation.Credit.Role;
                  SET result.Panel.Configuration.Layout = original.Panel.Configuration.Layout;
                  SET result.Panel.Configuration.Theme = original.Panel.Configuration.Theme;
                  CALL ManualReview();
                  SET result.Panel.Presentation.Credit.Language = original.Panel.Presentation.Credit.Language;
                  SET result.Panel.Presentation.Credit.Region = original.Panel.Presentation.Credit.Region;
                  RETURN TRUE;
                END; END MODULE;
                """, nestedDtoSchema("Exhibit", "Display-Text"), nestedDtoSchema("CatalogEntry", "Caption"));

        var result = generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        assertDraftXml(generation, new QName("Exhibit"), new QName("CatalogEntry"),
                example("""
                        <Exhibit><Panel><Presentation><Credit><Display-Text>Sunrise</Display-Text><Role>curator</Role><Language>en</Language><Region>west</Region>
                        </Credit></Presentation><Configuration><Layout>grid</Layout><Theme>blue</Theme></Configuration></Panel></Exhibit>
                        """, """
                        <CatalogEntry><Panel><Presentation><Credit><Caption>Sunrise</Caption><Role>curator</Role><Language>en</Language><Region>west</Region>
                        </Credit></Presentation><Configuration><Layout>grid</Layout><Theme>blue</Theme></Configuration></Panel></CatalogEntry>
                        """),
                example("<Exhibit><Panel><Presentation><Credit><Language/>"
                                + "</Credit></Presentation></Panel></Exhibit>",
                        "<CatalogEntry><Panel><Presentation><Credit><Language/>"
                                + "</Credit></Presentation></Panel></CatalogEntry>"),
                example("<Exhibit/>", "<CatalogEntry/>"));

        var java = Files.readString(generation.output().resolve("ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java"));
        for (String property : List.of("panel", "presentation", "credit", "configuration")) {
            assertTrue(java.contains("@Mapping(target = \"" + property + "\", source = \"" + property
                    + "\", qualifiedByName = "), java);
        }
        assertTrue(java.contains("@Mapping(target = \"caption\", source = \"displayText\""), java);
        assertTrue(java.contains("@Mapping(target = \"language\", source = \"language\""), java);
        assertFalse(java.contains("@Mapping(target = \"panel.presentation.credit.caption\""), java);
        for (String type : List.of("Panel", "Presentation", "Credit", "Configuration")) {
            assertTrue(java.lines().anyMatch(line -> line.contains("abstract ") && line.contains("." + type)
                    && line.contains("ru.petrovov.iib_camel.esql.generated.source.") && line.contains("ru.petrovov.iib_camel.esql.generated.target.")
                    && line.substring(line.indexOf("ru.petrovov.iib_camel.esql.generated.source.")).contains("." + type)), java);
        }
    }

    private static String nestedDtoSchema(String root, String caption) {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="%s"><xs:complexType><xs:sequence>
                    <xs:element name="Panel" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="Presentation" minOccurs="0"><xs:complexType><xs:sequence>
                        <xs:element name="Credit" minOccurs="0"><xs:complexType><xs:sequence>
                          <xs:element name="%s" type="xs:string" minOccurs="0"/>
                          <xs:element name="Role" type="xs:string" minOccurs="0"/>
                          <xs:element name="Language" type="xs:string" minOccurs="0"/>
                          <xs:element name="Region" type="xs:string" minOccurs="0"/>
                        </xs:sequence></xs:complexType></xs:element>
                      </xs:sequence></xs:complexType></xs:element>
                      <xs:element name="Configuration" minOccurs="0"><xs:complexType><xs:sequence>
                        <xs:element name="Layout" type="xs:string" minOccurs="0"/>
                        <xs:element name="Theme" type="xs:string" minOccurs="0"/>
                      </xs:sequence></xs:complexType></xs:element>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """.formatted(root, caption);
    }

    private static String gallerySchema(String root, String piece, String info, String name, String code) {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="%s"><xs:complexType><xs:sequence>
                    <xs:element name="Info" minOccurs="0"><xs:complexType><xs:sequence>
                      <xs:element name="%s" minOccurs="0"><xs:complexType><xs:sequence>
                        <xs:element name="%s" minOccurs="0"><xs:complexType><xs:sequence>
                          <xs:element name="%s" type="xs:string" minOccurs="0"/>
                          <xs:element name="Note" type="xs:string" minOccurs="0"/>
                          <xs:element name="%s" type="xs:string" minOccurs="0"/>
                        </xs:sequence></xs:complexType></xs:element>
                      </xs:sequence></xs:complexType></xs:element>
                    </xs:sequence></xs:complexType></xs:element>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """.formatted(root, piece, info, name, code);
    }

    private static String simpleDraftSchema(String root, String... fields) {
        return """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
                  <xs:element name="%s"><xs:complexType><xs:sequence>
                %s
                  </xs:sequence></xs:complexType></xs:element>
                </xs:schema>
                """.formatted(root, java.util.Arrays.stream(fields)
                .map(field -> "    <xs:element name=\"" + field + "\" type=\"xs:string\" minOccurs=\"0\"/>")
                .collect(java.util.stream.Collectors.joining("\n")));
    }

    private void verifyDraft(Generation generation, String label, String copied, String kind) throws Exception {
        verifyDraft(generation, label, copied, kind, "EsqlMapperDraftImpl", "mapDraft");
    }

    private void verifyDraft(Generation generation, String label, String copied, String kind, String implementation,
                             String entryPoint) throws Exception {
        try (var loader = compile(generation.output())) {
            var inputType = loader.loadClass("ru.petrovov.iib_camel.esql.generated.source.In");
            var outputType = loader.loadClass("ru.petrovov.iib_camel.esql.generated.target.Out");
            var type = loader.loadClass("ru.petrovov.iib_camel.esql.generated." + implementation);
            var mapper = type.getConstructor().newInstance();
            var input = inputType.getConstructor().newInstance();
            inputType.getMethod("setLabel", String.class).invoke(input, label);
            Object result = type.getMethod(entryPoint, inputType).invoke(mapper, input);
            assertEquals(copied, outputType.getMethod("getCopied").invoke(result));
            assertEquals(kind, outputType.getMethod("getKind").invoke(result));
            assertFalse(java.util.Arrays.stream(type.getMethods()).anyMatch(method -> method.getName().equals("map")));
        }
    }

    static Example example(String input, String expected) throws Exception {
        return new Example(parseXml(input), parseXml(expected), Map.of());
    }

    private static String assertReportOnly(Generation generation) throws Exception {
        var result = generate(generation, "--split-flow");
        assertEquals(2, result.exitCode(), result.diagnostics());
        try (var files = Files.list(generation.output())) {
            assertEquals(List.of("flow-diagnostics.md", "flow-report.md"), files.map(file -> file.getFileName().toString()).sorted().toList());
        }
        return Files.readString(generation.output().resolve("flow-report.md"));
    }

    private Generation stage(String profile) throws Exception {
        return stageSources(fixtureText(profile + "/map.esql"),
                fixtureText(profile + "/source.xsd"), fixtureText(profile + "/target.xsd"));
    }

    Generation stageSources(String esql, String source, String target) throws Exception {
        return new Generation(
                Files.writeString(temporary.resolve("source.esql"), esql),
                Files.writeString(temporary.resolve("source.xsd"), source),
                Files.writeString(temporary.resolve("target.xsd"), target),
                temporary.resolve("generated"));
    }

    static Result generate(Generation generation, String... options) {
        var arguments = new ArrayList<>(List.of("--input", generation.esql().toString(),
                "--source-xsd", generation.source().toString(), "--target-xsd", generation.target().toString(),
                "--output", generation.output().toString()));
        arguments.addAll(List.of(options));

        var diagnostics = new StringWriter();
        var command = new CommandLine(new EsqlMapStructCommand())
                .setOut(new PrintWriter(diagnostics)).setErr(new PrintWriter(diagnostics));
        int code = command.execute(arguments.toArray(String[]::new));
        return new Result(code, diagnostics.toString());
    }

    private void assertGeneratedMapping(Generation generation, String profile, boolean soap, String... scenarios)
            throws Exception {
        var examples = new ArrayList<Example>();
        for (String scenario : scenarios) {
            var prefix = profile + "/" + scenario + "/";
            examples.add(new Example(fixture(prefix + "input.xml"), fixture(prefix + "expected.xml"), Map.of()));
        }
        assertGeneratedMapping(generation, soap, examples);
    }

    void assertGeneratedMapping(Generation generation, boolean soap, List<Example> examples)
            throws Exception {
        assertGeneratedMapping(generation, soap, examples, null);
    }

    void assertGeneratedMapping(Generation generation, boolean soap, List<Example> examples,
                                        InvocationHandler repository) throws Exception {
        var manifest = new Properties();
        try (var reader = Files.newBufferedReader(generation.output().resolve("mapping.properties"))) {
            manifest.load(reader);
        }
        var sourceName = QName.valueOf(property(manifest, "sourceRoot"));
        var targetName = QName.valueOf(property(manifest, "targetRoot"));

        try (var loader = compile(generation.output())) {
            var inputType = loader.loadClass(property(manifest, "inputType"));
            var outputType = loader.loadClass(property(manifest, "outputType"));
            var implementation = loader.loadClass(property(manifest, "mapper") + "Impl");
            var mapper = implementation.getConstructor().newInstance();
            boolean needsContext = manifest.containsKey("environment.0");
            List<Class<?>> signature = new ArrayList<>();
            signature.add(inputType);
            if (needsContext) {
                signature.add(Map.class);
            }
            Object stub = null;
            if (repository != null) {
                var repositoryType = loader.loadClass(property(manifest, "lookupRepository"));
                signature.add(repositoryType);
                stub = Proxy.newProxyInstance(loader, new Class<?>[]{repositoryType}, repository);
            }
            var map = implementation.getMethod("map", signature.toArray(Class<?>[]::new));
            var jaxb = JAXBContext.newInstance(inputType, outputType);
            var unmarshaller = jaxb.createUnmarshaller();
            unmarshaller.setSchema(schema(generation.source()));
            var marshaller = jaxb.createMarshaller();
            marshaller.setSchema(schema(generation.target()));

            for (var example : examples) {
                var input = payload(example.input().getDocumentElement(), sourceName, soap);

                var value = unmarshaller.unmarshal(new DOMSource(input), inputType);
                assertEquals(sourceName, value.getName());
                List<Object> arguments = new ArrayList<>();
                arguments.add(value.getValue());
                if (needsContext) {
                    arguments.add(example.environment());
                }
                if (stub != null) {
                    arguments.add(stub);
                }
                var mapped = map.invoke(mapper, arguments.toArray());
                var target = new DOMResult();
                marshaller.marshal(element(targetName, outputType, mapped), target);
                assertXml(example.expected(), (Document) target.getNode());
            }
        }
    }

    private static Element payload(Element document, QName source, boolean soap) {
        if (soap) {
            assertTrue(matches(document, SOAP, "Envelope"), "Expected SOAP 1.1 Envelope");
            return child(child(document, SOAP, "Body", true), source.getNamespaceURI(),
                    source.getLocalPart(), true);
        }
        assertTrue(matches(document, source.getNamespaceURI(), source.getLocalPart()));
        return document;
    }

    private static Schema schema(Path path) throws SAXException {
        var factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory.newSchema(path.toFile());
    }

    private static String property(Properties manifest, String key) {
        var value = manifest.getProperty(key);
        assertNotNull(value, "Missing generated manifest property: " + key);
        return value;
    }

    private static <T> JAXBElement<T> element(QName name, Class<T> type, Object value) {
        return new JAXBElement<>(name, type, type.cast(value));
    }

    URLClassLoader compile(Path root, Class<?>... testDependencies) throws Exception {
        List<Path> sources;
        try (var files = Files.walk(root)) {
            Path testRoot = root.resolve("tests");
            sources = files.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> testDependencies.length != 0 || !path.startsWith(testRoot))
                    .sorted().toList();
        }
        assertFalse(sources.isEmpty(), "CLI did not emit Java sources");

        var directory = Files.createTempDirectory(temporary, "classes");
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "These generated-source tests require a JDK, not a JRE");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var entries = new ArrayList<>(List.of(classpathEntry(JAXBContext.class), classpathEntry(Mapper.class)));
        for (var dependency : testDependencies) {
            entries.add(classpathEntry(dependency));
        }
        var classpath = String.join(File.pathSeparator, entries);
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, files, diagnostics,
                    List.of("--release", "21", "-classpath", classpath, "-d", directory.toString(),
                            "-s", directory.toString()), null, files.getJavaFileObjectsFromPaths(sources));
            task.setProcessors(List.of(new MappingProcessor()));
            assertTrue(task.call(), () -> diagnostics.getDiagnostics().toString());
        }

        return new URLClassLoader(new URL[] {directory.toUri().toURL()}, getClass().getClassLoader());
    }

    private static String classpathEntry(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    record Example(Document input, Document expected, Map<String, String> environment) {
    }

    record Generation(Path esql, Path source, Path target, Path output) {
    }

    record Result(int exitCode, String diagnostics) {
    }
}
