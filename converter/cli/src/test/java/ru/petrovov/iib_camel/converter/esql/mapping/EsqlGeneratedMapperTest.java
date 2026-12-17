package ru.petrovov.iib_camel.converter.esql.mapping;

import org.apiguardian.api.API;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.SAXParseException;
import org.xmlunit.builder.DiffBuilder;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EsqlGeneratedMapperTest {

    private static final String MAPPER = "ru/petrovov/iib_camel/esql/generated/EsqlMapperDraft.java";
    private static final String ESQL = """
            CREATE COMPUTE MODULE Labels
              CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                DECLARE src REFERENCE TO InputRoot.XMLNSC.Palette.Pair;
                DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Chart;
                SET dst.Copies.Title = src.First;
                SET dst.Copies.Subtitle = src.Second;
                SET dst.Caption = COALESCE(src.First, src.Second, 'fallback');
                SET dst.Cleared = 'obsolete';
                SET dst.Cleared = NULL;
                RETURN TRUE;
              END;
            END MODULE;
            """;
    private static final String SOURCE = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="Palette"><xs:complexType><xs:sequence>
                <xs:element name="Pair" minOccurs="0"><xs:complexType><xs:sequence>
                  <xs:element name="First" type="xs:string" minOccurs="0"/>
                  <xs:element name="Second" type="xs:string" minOccurs="0"/>
                </xs:sequence></xs:complexType></xs:element>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;
    private static final String TARGET = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="Chart"><xs:complexType><xs:sequence>
                <xs:element name="Copies" minOccurs="0"><xs:complexType><xs:sequence>
                  <xs:element name="Title" type="xs:string" minOccurs="0"/>
                  <xs:element name="Subtitle" type="xs:string" minOccurs="0"/>
                </xs:sequence></xs:complexType></xs:element>
                <xs:element name="Caption" type="xs:string" minOccurs="0"/>
                <xs:element name="Cleared" type="xs:string" minOccurs="0"/>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;

    @TempDir
    Path temporary;

    private final EsqlXsdMapStructEndToEndTest cli = new EsqlXsdMapStructEndToEndTest();

    @Test
    void generatedAssertionsRejectAnOmittedLeafReversedCoalesceAndLostNullAssignment() throws Exception {
        var bundle = draft(ESQL);
        assertTrue(Files.isRegularFile(bundle.resolve("tests/ru/petrovov/iib_camel/esql/generated/EsqlMapperDraftTest.java")));
        assertTrue(Files.isRegularFile(bundle.resolve("tests/pom.xml")));
        var coverage = Files.readString(bundle.resolve("tests/test-coverage.md"));
        assertTrue(coverage.contains("4 из 4"), coverage);
        runTests(bundle);

        for (var mutation : List.of(
                ESQL.replace("SET dst.Copies.Title = src.First;", ""),
                ESQL.replace("src.First, src.Second", "src.Second, src.First"),
                ESQL.replace("SET dst.Cleared = NULL;", ""))) {
            var altered = draft(mutation);
            Files.copy(altered.resolve(MAPPER), bundle.resolve(MAPPER), StandardCopyOption.REPLACE_EXISTING);
            assertGeneratedFailure(bundle);
        }
    }

    @Test
    void xmlExamplesDistinguishEmptyFromMissingAndUseIndependentExpectedDocuments() throws Exception {
        var fixtures = Files.createDirectory(temporary.resolve("cases"));
        fixture(fixtures, "first", "<Palette><Pair><First>blue</First><Second>red</Second></Pair></Palette>",
                "<Chart><Copies><Title>blue</Title><Subtitle>red</Subtitle></Copies><Caption>blue</Caption></Chart>");
        fixture(fixtures, "second", "<Palette><Pair><Second>red</Second></Pair></Palette>",
                "<Chart><Copies><Subtitle>red</Subtitle></Copies><Caption>red</Caption></Chart>");
        fixture(fixtures, "empty", "<Palette><Pair><First/><Second>red</Second></Pair></Palette>",
                "<Chart><Copies><Title/><Subtitle>red</Subtitle></Copies><Caption/></Chart>");
        fixture(fixtures, "missing", "<Palette/>", "<Chart><Caption>fallback</Caption></Chart>");

        var bundle = draftInFixtureDirectory(ESQL);
        runTests(bundle);

        Files.writeString(fixtures.resolve("missing/expected.xml"), "<Chart><Caption/></Chart>");
        Files.move(bundle, temporary.resolve("first-bundle"));
        var mismatch = draftInFixtureDirectory(ESQL);
        assertGeneratedFailure(mismatch);
    }

    @Test
    void incompleteFixtureDoesNotPublishAPartialBundle() throws Exception {
        var fixtures = Files.createDirectory(temporary.resolve("cases"));
        Files.writeString(Files.createDirectory(fixtures.resolve("missing")).resolve("input.xml"), "<Palette/>");
        cli.temporary = temporary;
        var generation = cli.stageSources(ESQL, SOURCE, TARGET);
        var result = EsqlXsdMapStructEndToEndTest.generate(generation, "--draft-mapper");
        assertEquals(2, result.exitCode(), result.diagnostics());
        assertTrue(result.diagnostics().contains("expected.xml"), result.diagnostics());
        assertFalse(Files.exists(generation.output()));
    }

    @Test
    void generatedXmlTestRejectsDoctypesBeforeResolvingEntities() throws Exception {
        var fixtures = Files.createDirectory(temporary.resolve("cases"));
        fixture(fixtures, "doctype", """
                <!DOCTYPE Palette [<!ENTITY shade SYSTEM "urn:example:shade">]>
                <Palette><Pair><First>&shade;</First></Pair></Palette>
                """, "<Chart/>");
        var bundle = draftInFixtureDirectory(ESQL);
        var failure = assertThrows(InvocationTargetException.class, () -> runTests(bundle));
        var error = assertInstanceOf(SAXParseException.class, failure.getCause());
        assertTrue(error.getMessage().contains("DOCTYPE"), error::getMessage);
    }

    private static void fixture(Path root, String name, String input, String expected) throws Exception {
        var directory = Files.createDirectory(root.resolve(name));
        Files.writeString(directory.resolve("input.xml"), input);
        Files.writeString(directory.resolve("expected.xml"), expected);
    }

    private Path draft(String esql) throws Exception {
        return draft(esql, Files.createTempDirectory(temporary, "generation"));
    }

    private Path draftInFixtureDirectory(String esql) throws Exception {
        return draft(esql, temporary);
    }

    private Path draft(String esql, Path directory) throws Exception {
        cli.temporary = directory;
        var generation = cli.stageSources(esql, SOURCE, TARGET);
        var result = EsqlXsdMapStructEndToEndTest.generate(generation, "--draft-mapper");
        assertEquals(0, result.exitCode(), result.diagnostics());
        return generation.output();
    }

    private void assertGeneratedFailure(Path bundle) {
        var failure = assertThrows(InvocationTargetException.class, () -> runTests(bundle));
        assertInstanceOf(AssertionError.class, failure.getCause());
    }

    private void runTests(Path bundle) throws Exception {
        try (var loader = cli.compile(bundle, Test.class, API.class, DiffBuilder.class)) {
            var type = loader.loadClass("ru.petrovov.iib_camel.esql.generated.EsqlMapperDraftTest");
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            int executed = 0;
            for (var method : type.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Test.class) || method.isAnnotationPresent(Disabled.class)) {
                    continue;
                }
                method.setAccessible(true);
                method.invoke(constructor.newInstance());
                executed++;
            }
            assertTrue(executed > 0, "No runnable generated JUnit tests");
        }
    }
}
