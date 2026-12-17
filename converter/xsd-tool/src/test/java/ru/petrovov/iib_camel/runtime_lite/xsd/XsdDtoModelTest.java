package ru.petrovov.iib_camel.runtime_lite.xsd;

import jakarta.xml.bind.annotation.XmlElement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import javax.xml.namespace.QName;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XsdDtoModelTest {

    private static final String DTO_PACKAGE = "sample.model";
    private static final String NS = "urn:sample:root";
    private static final QName ROOT = new QName(NS, "Record");
    private static final QName OTHER = new QName(NS, "Alternate");

    @TempDir
    Path temporary;

    @Test
    void exposesExactNamedRootAndNestedQualifiedAndUnqualifiedAccessors() throws Exception {
        Files.writeString(temporary.resolve("shared.xsd"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" targetNamespace="urn:sample:fields">
                  <xs:complexType name="Contents">
                    <xs:sequence>
                      <xs:element name="display-name" type="xs:string"/>
                      <xs:element name="tag" type="xs:string" form="qualified" minOccurs="0"/>
                    </xs:sequence>
                  </xs:complexType>
                </xs:schema>
                """);
        var schema = write("""
                <xs:import namespace="urn:sample:fields" schemaLocation="shared.xsd"/>
                <xs:complexType name="Packet">
                  <xs:sequence>
                    <xs:element name="id" type="xs:string"/>
                    <xs:element name="payload" type="f:Contents" minOccurs="0"/>
                  </xs:sequence>
                </xs:complexType>
                <xs:element name="Record" type="r:Packet"/>
                """);
        Path out = temporary.resolve("dto");

        var model = XsdDtoModel.generate(schema, null, DTO_PACKAGE, out, diagnostics());
        assertEquals(ROOT, model.root());
        assertEquals(DTO_PACKAGE + ".Packet", model.javaType());
        assertTrue(Files.isRegularFile(out.resolve("sample/model/Packet.java")));

        var fields = model.fields();
        assertEquals(3, fields.size());
        var id = fields.get(List.of(ROOT, new QName(NS, "id")));
        assertTrue(id.required());
        assertEquals(List.of(new XsdDtoModel.Step("getId", "setId", "java.lang.String", true)), id.steps());

        var name = fields.get(List.of(ROOT, new QName(NS, "payload"), new QName("display-name")));
        assertFalse(name.required());
        assertEquals(List.of(
                new XsdDtoModel.Step("getPayload", "setPayload", DTO_PACKAGE + ".Contents", false),
                new XsdDtoModel.Step("getDisplayName", "setDisplayName", "java.lang.String", true)), name.steps());
        var tag = fields.get(List.of(ROOT, new QName(NS, "payload"), new QName("urn:sample:fields", "tag")));
        assertFalse(tag.steps().get(1).required());
    }

    @Test
    void requiresExplicitQNameWhenSeveralEntryRootsExistAndSupportsAnonymousNestedClass() throws Exception {
        var schema = write("""
                <xs:element name="Record" type="xs:string"/>
                <xs:element name="Alternate">
                  <xs:complexType><xs:sequence>
                    <xs:element name="meta">
                      <xs:complexType><xs:sequence>
                        <xs:element name="value" type="xs:string"/>
                      </xs:sequence></xs:complexType>
                    </xs:element>
                  </xs:sequence></xs:complexType>
                </xs:element>
                """);
        var out = temporary.resolve("dto");
        assertThrows(IllegalArgumentException.class,
                () -> XsdDtoModel.generate(schema, null, DTO_PACKAGE, out, diagnostics()));
        assertFalse(Files.exists(out));
        assertThrows(IllegalArgumentException.class,
                () -> XsdDtoModel.generate(schema, new QName("Alternate"), DTO_PACKAGE, out, diagnostics()));
        var model = XsdDtoModel.generate(schema, OTHER, DTO_PACKAGE, out, diagnostics());
        assertEquals(DTO_PACKAGE + ".Alternate", model.javaType());
        var field = model.fields().get(List.of(OTHER, new QName(NS, "meta"), new QName(NS, "value")));
        assertTrue(field.required());
        assertEquals(DTO_PACKAGE + ".Alternate.Meta", field.steps().getFirst().javaType());
    }

    @Test
    void detectsActualNamedBindingAndSkipsExistingDtoNestedAndFactoryNames() throws Exception {
        var schema = write("""
                <xs:complexType name="Document2"><xs:sequence>
                  <xs:element name="value" type="xs:string"/>
                </xs:sequence></xs:complexType>
                <xs:complexType name="Document4Document3"><xs:sequence>
                  <xs:element name="value" type="xs:string"/>
                </xs:sequence></xs:complexType>
                <xs:complexType name="Document"><xs:sequence>
                  <xs:element name="entry" type="r:Document2"/>
                  <xs:element name="other" type="r:Document4Document3"/>
                  <xs:element name="document3"><xs:complexType><xs:sequence>
                    <xs:element name="note" type="xs:string"/>
                  </xs:sequence></xs:complexType></xs:element>
                </xs:sequence></xs:complexType>
                <xs:element name="Record" type="r:Document"/>
                <xs:element name="Alternate" type="r:Document"/>
                """);
        var source = XsdDtoModel.generate(schema, ROOT, "sample.source", temporary.resolve("source"), diagnostics());
        assertEquals("sample.source.Document", source.javaType());

        var out = temporary.resolve("target");
        var target = XsdDtoModel.generate(schema, OTHER, DTO_PACKAGE, out, diagnostics(), false, source);
        assertEquals(OTHER, target.root());
        assertEquals("sample.model.Document5", target.javaType());
        var field = target.fields().get(List.of(OTHER, new QName(NS, "document3"), new QName(NS, "note")));
        assertEquals("sample.model.Document5.Document3", field.steps().getFirst().javaType());
        assertTrue(Files.isRegularFile(out.resolve("sample/model/Document2.java")));
        var dto = Files.readString(out.resolve("sample/model/Document5.java"));
        assertTrue(dto.contains("@XmlType(name = \"Document\""), dto);
        var factory = Files.readString(out.resolve("sample/model/ObjectFactory.java"));
        assertTrue(factory.contains("name = \"Alternate\""), factory);
        assertTrue(factory.contains("JAXBElement<Document5> createAlternate("), factory);
    }

    @Test
    void exposesRepeatedStringsAndComplexRowsBelowAnOptionalContainer() throws Exception {
        var schema = write("""
                <xs:element name="Record">
                  <xs:complexType><xs:sequence>
                    <xs:element name="id" type="xs:string"/>
                    <xs:element name="container" minOccurs="0">
                      <xs:complexType><xs:sequence>
                        <xs:element name="entry-tag" type="xs:string" minOccurs="0" maxOccurs="unbounded"/>
                        <xs:element name="row" minOccurs="2" maxOccurs="4">
                          <xs:complexType><xs:sequence>
                            <xs:element name="value" type="xs:string"/>
                          </xs:sequence></xs:complexType>
                        </xs:element>
                      </xs:sequence></xs:complexType>
                    </xs:element>
                  </xs:sequence></xs:complexType>
                </xs:element>
                """);
        var out = temporary.resolve("dto");
        var model = XsdDtoModel.generate(schema, ROOT, DTO_PACKAGE, out, diagnostics(), true);
        var container = new QName(NS, "container");
        var row = new QName(NS, "row");
        var tags = model.nodes().get(List.of(ROOT, container, new QName(NS, "entry-tag")));
        var rows = model.nodes().get(List.of(ROOT, container, row));
        var value = model.nodes().get(List.of(ROOT, container, row, new QName(NS, "value")));
        var containerStep = new XsdDtoModel.NodeStep("getContainer", "setContainer", DTO_PACKAGE + ".Record.Container", 0, 1);
        var rowStep = new XsdDtoModel.NodeStep("getRow", null, DTO_PACKAGE + ".Record.Container.Row", 2, 4);
        var tagsStep = new XsdDtoModel.NodeStep("getEntryTag", null, "java.lang.String", 0, -1);
        assertEquals(List.of(containerStep, tagsStep), tags.steps());
        assertEquals(List.of(containerStep, rowStep), rows.steps());
        assertEquals(List.of(containerStep, rowStep,
                new XsdDtoModel.NodeStep("getValue", "setValue", "java.lang.String", 1, 1)), value.steps());
        assertEquals(List.of(List.of(ROOT, new QName(NS, "id"))), List.copyOf(model.fields().keySet()));
        assertFalse(containerStep.collection());
        assertTrue(rowStep.collection());
        assertTrue(tagsStep.collection());

        var classes = Files.createDirectory(temporary.resolve("classes"));
        var bindingApi = Path.of(XmlElement.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var compilerArgs = new ArrayList<>(List.of("--release", "21", "-classpath", bindingApi.toString(),
                "-d", classes.toString()));
        try (var files = Files.walk(out)) {
            files.filter(file -> file.toString().endsWith(".java"))
                    .forEach(file -> compilerArgs.add(file.toString()));
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, compilerArgs.toArray(String[]::new)));
        try (var loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader())) {
            var containerClass = loader.loadClass(DTO_PACKAGE + ".Record$Container");
            var instance = containerClass.getDeclaredConstructor().newInstance();
            var tagsGetter = containerClass.getMethod(tagsStep.getter());
            var rowsGetter = containerClass.getMethod(rowStep.getter());
            assertEquals("java.util.List<java.lang.String>", tagsGetter.getGenericReturnType().getTypeName());
            assertEquals("java.util.List<sample.model.Record$Container$Row>", rowsGetter.getGenericReturnType().getTypeName());
            assertSame(assertInstanceOf(List.class, tagsGetter.invoke(instance)), tagsGetter.invoke(instance));
            assertSame(assertInstanceOf(List.class, rowsGetter.invoke(instance)), rowsGetter.invoke(instance));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<xs:element name='field' type='xs:string' maxOccurs='2' nillable='true'/>",
            "<xs:element name='field' type='xs:integer' maxOccurs='unbounded'/>",
            "<xs:choice maxOccurs='2'><xs:element name='field' type='xs:string'/></xs:choice>"
    })
    void collectionsDoNotEnableUnsupportedItemTypesOrRepeatedGroups(String children) throws Exception {
        var schema = write("<xs:element name='Record'><xs:complexType><xs:sequence>" + children
                + "</xs:sequence></xs:complexType></xs:element>");
        var out = temporary.resolve("dto");
        var error = assertThrows(IllegalArgumentException.class,
                () -> XsdDtoModel.generate(schema, ROOT, DTO_PACKAGE, out, diagnostics(), true));
        assertTrue(error.getMessage().contains("XSD path"), error.getMessage());
        assertFalse(Files.exists(out));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<xs:choice><xs:element name='field' type='xs:string'/></xs:choice>",
            "<xs:sequence><xs:element name='field' type='xs:string' maxOccurs='unbounded'/></xs:sequence>",
            "<xs:sequence><xs:element name='field' type='xs:string' nillable='true'/></xs:sequence>",
            "<xs:sequence><xs:element name='field' type='xs:string' default='x'/></xs:sequence>",
            "<xs:sequence><xs:element name='field' type='xs:string' fixed='x'/></xs:sequence>",
            "<xs:sequence><xs:element name='field' type='xs:integer'/></xs:sequence>",
            "<xs:sequence><xs:any/></xs:sequence>",
            "<xs:sequence><xs:element name='field' type='xs:string'/></xs:sequence><xs:attribute name='code'/>"
    })
    void rejectsUnsupportedContentBeforeWritingAnyDto(String content) throws Exception {
        var schema = write("<xs:element name='Record'><xs:complexType>" + content
                + "</xs:complexType></xs:element>");
        var out = temporary.resolve("dto");
        var error = assertThrows(IllegalArgumentException.class,
                () -> XsdDtoModel.generate(schema, ROOT, DTO_PACKAGE, out, diagnostics()));
        assertTrue(error.getMessage().contains("XSD path"), error.getMessage());
        assertFalse(Files.exists(out));
    }

    @Test
    void refusesExternalSchemaLocationsAndDtdBeforePublishing() throws Exception {
        var out = temporary.resolve("dto");
        var schema = write("""
                <xs:include schemaLocation="https://example.invalid/blocked.xsd"/>
                <xs:element name="Record" type="xs:string"/>
                """);
        var dependency = assertThrows(Exception.class,
                () -> XsdDtoModel.generate(schema, null, DTO_PACKAGE, out, diagnostics()));
        assertTrue(dependency.getMessage().contains("relative schema locations"));
        assertFalse(Files.exists(out));

        Files.writeString(schema, "<!DOCTYPE xs:schema []>" + Files.readString(schema));
        var dtd = assertThrows(Exception.class,
                () -> XsdDtoModel.generate(schema, null, DTO_PACKAGE, out, diagnostics()));
        assertTrue(dtd.getMessage().contains("DOCTYPE"));
        assertFalse(Files.exists(out));
    }

    private Path write(String content) throws Exception {
        return Files.writeString(temporary.resolve("entry.xsd"), """
                <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
                           xmlns:r="urn:sample:root" xmlns:f="urn:sample:fields"
                           targetNamespace="urn:sample:root" elementFormDefault="qualified">
                """ + content + "</xs:schema>");
    }

    private static PrintWriter diagnostics() {
        return new PrintWriter(new StringWriter());
    }
}
