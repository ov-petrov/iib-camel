package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EsqlRoutineExpansionTest {

    @Test
    void expandsReferenceWritesAndNestedFunctionsAtEachCallSite() {
        var source = module("""
            DECLARE src REFERENCE TO InputRoot.XMLNSC.Paint;
            DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Print;
            CALL Fill(src, dst);
            SET dst.Second = Caption(src.Other, 'next');
            """, """
            CREATE PROCEDURE Fill(IN sample REFERENCE, INOUT result REFERENCE)
            BEGIN
              CALL Copy(sample."Short-Name", result);
              IF sample.Code = 'ok' THEN
                SET result.Tag VALUE = sample.Code;
              END IF;
            END;
            CREATE PROCEDURE Copy(IN title CHARACTER, INOUT item REFERENCE)
            BEGIN
              SET item.First = Caption(title, 'none');
            END;
            CREATE FUNCTION Caption(IN value CONSTANT CHAR, IN fallback CHAR) RETURNS CHARACTER
            BEGIN
              DECLARE cleaned CHARACTER TRIM(value);
              RETURN COALESCE(cleaned, fallback);
            END;
            """);

        String expanded = EsqlRoutineExpansion.expand(source, false);
        assertTrue(expanded.contains("CREATE PROCEDURE Fill"), expanded);
        String main = EsqlRoutineExpansion.mainOnly(expanded);
        assertTrue(main.contains("SET dst.First = COALESCE(TRIM(src.\"Short-Name\"), 'none');"), main);
        assertTrue(main.contains("IF src.Code = 'ok' THEN SET dst.Tag VALUE = src.Code; END IF;"), main);
        assertTrue(main.contains("SET dst.Second = COALESCE(TRIM(src.Other), 'next');"), main);
        assertFalse(main.contains("CREATE PROCEDURE"));
        assertFalse(main.contains("CALL"));
    }

    @Test
    void reducesLocalStateAndElseIfToASearchedCase() {
        var source = module("SET OutputRoot.XMLNSC.Label.Color = SelectColor(InputRoot.XMLNSC.Sample);", """
            CREATE FUNCTION SelectColor(IN sample REFERENCE) RETURNS CHAR
            BEGIN
              DECLARE color CHARACTER 'plain';
              DECLARE size CONSTANT INTEGER LENGTH(sample.Name);
              IF size = 4 OR sample.Mode = 'day' THEN
                SET color = SUBSTRING(sample.Name FROM 1 FOR 2);
              ELSEIF sample.Mode = 'night' THEN
                SET color = 'dark';
              END IF;
              RETURN color;
            END;
            """);
        String main = EsqlRoutineExpansion.mainOnly(EsqlRoutineExpansion.expand(source, false));
        assertTrue(main.contains("CASE WHEN LENGTH(InputRoot.XMLNSC.Sample.Name) = 4 OR InputRoot.XMLNSC.Sample.Mode = 'day'"), main);
        assertTrue(main.contains("THEN SUBSTRING(InputRoot.XMLNSC.Sample.Name FROM 1 FOR 2)"), main);
        assertTrue(main.contains("ELSE CASE WHEN InputRoot.XMLNSC.Sample.Mode = 'night' THEN 'dark' ELSE 'plain' END END"), main);
    }

    @Test
    void substitutesAnEarlyReturnWithoutChangingQuotedNamesOrLiteralContents() {
        String source = module("SET OutputRoot.XMLNSC.Label.Text = Pick(InputRoot.XMLNSC.Sample);", """
            CREATE FUNCTION Pick(IN item REFERENCE) RETURNS CHARACTER
            BEGIN
              IF item.item = 'day' THEN
                RETURN 'item';
              END IF;
              RETURN item."item";
            END;
            """);
        String main = EsqlRoutineExpansion.mainOnly(EsqlRoutineExpansion.expand(source, false));
        assertTrue(main.contains("CASE WHEN InputRoot.XMLNSC.Sample.item = 'day' THEN 'item' ELSE InputRoot.XMLNSC.Sample.\"item\" END"), main);
    }

    @Test
    void keepsAStaticExistenceCheckForTheRepositoryBinder() {
        var source = module("SET OutputRoot.XMLNSC.Label.Color = IsKnown(InputRoot.XMLNSC.Sample);", """
            CREATE FUNCTION IsKnown(IN item REFERENCE) RETURNS CHAR
            BEGIN
              IF EXISTS(SELECT 1 FROM Database.Catalog.Colors AS t WHERE t.Name = TRIM(item.Name)) THEN
                RETURN 'known';
              ELSE
                RETURN 'new';
              END IF;
            END;
            """);
        var expanded = EsqlRoutineExpansion.mainOnly(EsqlRoutineExpansion.expand(source, false));
        assertTrue(expanded.contains("CASE WHEN EXISTS(SELECT 1 FROM Database.Catalog.Colors AS t "
            + "WHERE t.Name = TRIM(InputRoot.XMLNSC.Sample.Name)) THEN 'known' ELSE 'new' END"), expanded);
        var unknown = source.replace("TRIM(item.Name)", "TRIM(other.Name)");
        assertEquals(unknown, EsqlRoutineExpansion.expand(unknown, true));
    }

    @Test
    void preservesUnverifiedCallsAndDoesNotExtractAssignmentsFromPartialBodies() {
        var source = module("CALL UpdateLabel(InputRoot.XMLNSC.Paint, OutputRoot.XMLNSC.Print);", """
            CREATE PROCEDURE UpdateLabel(IN sample REFERENCE, INOUT dst REFERENCE)
            BEGIN
              SET dst.Kind = sample.Mode;
              PROPAGATE;
            END;
            """);
        assertEquals(source, EsqlRoutineExpansion.expand(source, true));
        assertEquals(source, EsqlRoutineExpansion.expand(source, false));
    }

    @Test
    void rejectsRecursionAndAmbiguityAndLeavesTheirDraftsForManualReview() {
        String recursive = module("SET OutputRoot.XMLNSC.Label.Text = F('x');", """
            CREATE FUNCTION F(IN v CHAR) RETURNS CHAR RETURN G(v);
            CREATE FUNCTION G(IN v CHAR) RETURNS CHAR RETURN F(v);
            """);
        String ambiguous = module("SET OutputRoot.XMLNSC.Label.Text = F('x');", """
            CREATE FUNCTION F(IN v CHAR) RETURNS CHAR RETURN 'one';
            CREATE FUNCTION F(IN v CHAR) RETURNS CHAR RETURN 'two';
            """);
        for (String source : new String[]{recursive, ambiguous}) {
            var failure = assertThrows(IllegalArgumentException.class, () -> EsqlRoutineExpansion.expand(source, false));
            assertTrue(failure.getMessage().startsWith("ESQL "), failure::getMessage);
            assertEquals(source, EsqlRoutineExpansion.expand(source, true));
        }
    }

    @Test
    void uncalledRoutinesAreRemovedWithoutChangingTheLineNumbersOfMain() {
        String source = """
            CREATE COMPUTE MODULE Demo
              CREATE FUNCTION Helper() RETURNS CHAR RETURN 'unused';
              CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                SET OutputRoot.XMLNSC.Result.Label = 'Helper()';
                RETURN TRUE;
              END;
            END MODULE;
            """;
        assertEquals(source, EsqlRoutineExpansion.expand(source, false));
        var main = EsqlRoutineExpansion.mainOnly(source);
        assertEquals(source.indexOf("CREATE FUNCTION Main"), main.indexOf("CREATE FUNCTION Main"));
        assertTrue(main.contains("'Helper()'"), main);
        assertFalse(main.contains("unused"), main);
    }

    private static String module(String body, String helpers) {
        return """
            CREATE COMPUTE MODULE Demo
              CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                %s
                RETURN TRUE;
              END;
              %s
            END MODULE;
            """.formatted(body, helpers);
    }
}
