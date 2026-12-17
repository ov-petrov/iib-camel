package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EsqlDtoImportsTest {

    @Test
    void importsTopLevelTypesAndKeepsNestedNamesRelativeToThem() {
        var imports = new EsqlDtoImports("sample.mapper", "TransferMapper", "sample.input.Request",
                "sample.output.Response");

        assertEquals("Request.Details.Line", imports.reference("sample.input.Request.Details.Line"));
        assertEquals("Response.Details.Line", imports.reference("sample.output.Response.Details.Line"));
        assertEquals("Description", imports.reference("sample.input.Description"));

        var header = new StringBuilder();
        imports.appendTo(header);
        assertEquals("""
                import sample.input.Description;
                import sample.input.Request;
                import sample.output.Response;
                """, header.toString());
    }

    @Test
    void qualifiesCollisionsInsteadOfIntroducingAnAmbiguousImport() {
        var imports = new EsqlDtoImports("sample.mapper", "TransferMapper", "sample.input.Request",
                "sample.output.Response");

        assertEquals("Details", imports.reference("sample.input.Details"));
        assertEquals("sample.output.Details", imports.reference("sample.output.Details"));
        assertEquals("sample.input.Mapping.Child", imports.reference("sample.input.Mapping.Child"));
        assertEquals("sample.input.TransferMapper", imports.reference("sample.input.TransferMapper"));
        assertEquals("java.lang.String", imports.reference("java.lang.String"));
    }
}
