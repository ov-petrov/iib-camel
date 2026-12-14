package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XsdSubtreeCopyTest {

    private static final String SCHEMA = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="%s"><xs:complexType><xs:sequence>
                <xs:element name="Shelf"><xs:complexType><xs:sequence>
                  %s
                </xs:sequence></xs:complexType></xs:element>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;
    private static final String TAG = "<xs:element name=\"Tag\" type=\"xs:string\" minOccurs=\"0\"/>";
    private static final String CODE = "<xs:element name=\"Code\" type=\"xs:string\"/>";

    @TempDir
    Path temporary;

    @Test
    void refusesLossySubtreeAndDifferentOrder() throws Exception {
        reject("SET OutputRoot.XMLNSC.Catalog.Shelf = InputRoot.XMLNSC.Shop.Shelf;",
                TAG, "identical relative QName paths");
        reject("SET OutputRoot.XMLNSC.Catalog.Shelf = InputRoot.XMLNSC.Shop.Shelf;",
                CODE + TAG, "sequence order");
    }

    @Test
    void refusesOptionalFieldCopiedToMandatoryTargetEvenAfterPriorWrite() throws Exception {
        reject("""
                SET OutputRoot.XMLNSC.Catalog.Shelf.Tag = 'prior';
                SET OutputRoot.XMLNSC.Catalog.Shelf = InputRoot.XMLNSC.Shop.Shelf;
                """, TAG.replace("minOccurs=\"0\"", "minOccurs=\"1\"") + CODE, "Required target XSD field");
    }

    @Test
    void rejectsOutputReadBeforeAssignmentAndUncheckedContextForRequiredField() throws Exception {
        reject("SET OutputRoot.XMLNSC.Catalog.Shelf.Code = OutputRoot.XMLNSC.Catalog.Shelf.Code;",
                TAG + CODE, "previous payload write");
        reject("SET OutputRoot.XMLNSC.Catalog.Shelf.Code = Environment.Display.Code;",
                TAG + CODE, "Required target XSD field");
    }

    private void reject(String statements, String targetFields, String reason) throws Exception {
        var esql = """
                CREATE COMPUTE MODULE StoreDisplay
                  CREATE FUNCTION Main() RETURNS BOOLEAN
                  BEGIN
                    %s
                    RETURN TRUE;
                  END;
                END MODULE;
                """.formatted(statements);
        var source = Files.writeString(temporary.resolve("source.xsd"), SCHEMA.formatted("Shop", TAG + CODE));
        var target = Files.writeString(temporary.resolve("target.xsd"), SCHEMA.formatted("Catalog", targetFields));
        var output = temporary.resolve("generated");
        var error = assertThrows(IllegalArgumentException.class, () -> EsqlXsdMapStructCompiler.generate(
                esql, source, target, null, null, "example", "DisplayMapper", output,
                new PrintWriter(new StringWriter()), true));
        assertTrue(error.getMessage().contains(reason), error::getMessage);
        assertTrue(error.getMessage().contains("ESQL "), error::getMessage);
        assertFalse(Files.exists(output));
    }
}
