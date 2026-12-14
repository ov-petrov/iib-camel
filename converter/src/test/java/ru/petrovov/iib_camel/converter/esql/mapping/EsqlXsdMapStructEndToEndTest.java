package ru.petrovov.iib_camel.converter.esql.mapping;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.dom.DOMSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;

import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mapstruct.Mapper;
import org.mapstruct.ap.MappingProcessor;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import picocli.CommandLine;

import ru.petrovov.iib_camel.converter.cli.EsqlMapStructCommand;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.SOAP;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.assertXml;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.child;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.fixture;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.fixtureText;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.matches;

class EsqlXsdMapStructEndToEndTest {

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

    private Generation stage(String profile) throws Exception {
        return new Generation(
                Files.writeString(temporary.resolve("source.esql"), fixtureText(profile + "/map.esql")),
                Files.writeString(temporary.resolve("source.xsd"), fixtureText(profile + "/source.xsd")),
                Files.writeString(temporary.resolve("target.xsd"), fixtureText(profile + "/target.xsd")),
                temporary.resolve("generated"));
    }

    private static Result generate(Generation generation, String... options) {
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
            var map = implementation.getMethod("map", inputType);
            var jaxb = JAXBContext.newInstance(inputType, outputType);
            var unmarshaller = jaxb.createUnmarshaller();
            unmarshaller.setSchema(schema(generation.source()));
            var marshaller = jaxb.createMarshaller();
            marshaller.setSchema(schema(generation.target()));

            for (String scenario : scenarios) {
                var prefix = profile + "/" + scenario + "/";
                var xml = fixture(prefix + "input.xml").getDocumentElement();
                var input = payload(xml, sourceName, soap);

                var value = unmarshaller.unmarshal(new DOMSource(input), inputType);
                assertEquals(sourceName, value.getName());
                var mapped = map.invoke(mapper, value.getValue());
                var target = new DOMResult();
                marshaller.marshal(element(targetName, outputType, mapped), target);
                assertXml(fixture(prefix + "expected.xml"), (Document) target.getNode());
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

    private URLClassLoader compile(Path root) throws Exception {
        List<Path> sources;
        try (var files = Files.walk(root)) {
            sources = files.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        assertFalse(sources.isEmpty(), "CLI did not emit Java sources");

        var directory = Files.createDirectory(temporary.resolve("classes"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "These generated-source tests require a JDK, not a JRE");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var classpath = String.join(File.pathSeparator, classpathEntry(JAXBContext.class), classpathEntry(Mapper.class));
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

    private record Generation(Path esql, Path source, Path target, Path output) {
    }

    private record Result(int exitCode, String diagnostics) {
    }
}
