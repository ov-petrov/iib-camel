package ru.petrovov.iib_camel.runtime_lite.xsd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.xml.namespace.QName;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
