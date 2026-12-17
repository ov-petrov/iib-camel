package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EsqlRowProceduresTest {

    private static final String BY_VARIANT = """
        CREATE PROCEDURE FindShade(IN pigment CHARACTER, IN variant CONSTANT CHAR, INOUT chosen REFERENCE)
        BEGIN
            DECLARE queryText CHARACTER;
            DECLARE result ROW;
            SET queryText = 'SELECT * FROM swatches ';
            CASE variant
                WHEN 'primary' THEN
                    SET result.hits[] = PASSTHRU(queryText || 'WHERE label = ?'
                        TO Database.Palette VALUES (pigment));
                WHEN 'alternative' THEN
                    SET result.hits[] = PASSTHRU(queryText || 'WHERE nickname = ?
                        UNION ALL SELECT * FROM aliases WHERE label = ? AND note <> ''?'';'
                        TO Database.Palette VALUES (pigment, pigment));
            END CASE;
            SET chosen = result.hits[1];
        END;
        """;

    @Test
    void recognizesTheWholeProcedureAsOneExternalRowOperation() {
        var tokens = new EsqlFlowTokens("""
            CREATE COMPUTE MODULE Demo
            CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                DECLARE selected ROW;
                CALL FindShade('blue', 'primary', selected);
                RETURN TRUE;
            END;
            """ + BY_VARIANT + "END MODULE;").scan();
        var index = EsqlRoutineIndex.scan(tokens);
        var main = index.routines().getFirst();
        int callToken = IntStream.range(main.bodyStart(), main.bodyEnd())
            .filter(i -> tokens.get(i).text().equals("CALL")).findFirst().orElseThrow();
        var call = index.callAt(callToken + 1);
        var procedure = index.resolve(call, main.module());
        assertTrue(EsqlRowProcedures.supports(tokens, procedure));
        assertEquals(2, EsqlRowProcedures.inputs(tokens, procedure));
        assertFalse(EsqlRowProcedures.supports(tokens, main));
        assertFalse(EsqlRowProcedures.supports(tokens, null));
    }

    @Test
    void recognizesAStandaloneLiteralQueryWithoutCase() {
        var tokens = new EsqlFlowTokens("""
            CREATE PROCEDURE FindDisplay(IN item CHAR, INOUT selected REFERENCE)
            BEGIN
                DECLARE choices ROW;
                SET choices.rows[] = PASSTHRU('SELECT * FROM exhibits WHERE tag = ?'
                    TO Database.Gallery VALUES (item));
                SET selected = choices.rows[1];
            END;
            """).scan();
        var procedure = EsqlRoutineIndex.scan(tokens).routines().getFirst();
        assertEquals(1, EsqlRowProcedures.inputs(tokens, procedure));
    }

    @ParameterizedTest
    @MethodSource("unsupported")
    void refusesToHideAdditionalStatementsAndUnknownDependencies(String source) {
        var tokens = new EsqlFlowTokens(source).scan();
        var procedure = EsqlRoutineIndex.scan(tokens).routines().getFirst();
        assertFalse(EsqlRowProcedures.supports(tokens, procedure));
        assertEquals(-1, EsqlRowProcedures.inputs(tokens, procedure));
    }

    private static Stream<String> unsupported() {
        return Stream.of(
            BY_VARIANT.replace("IN pigment", "OUT pigment"),
            BY_VARIANT.replace("variant CONSTANT CHAR", "variant INTEGER"),
            BY_VARIANT.replace("chosen REFERENCE)", "chosen REFERENCE, IN other CHAR)"),
            BY_VARIANT.replace("SET chosen =", "SET Environment.Label = 'other'; SET chosen ="),
            BY_VARIANT.replace("SET chosen =", "CALL LogVisit(); SET chosen ="),
            BY_VARIANT.replace("CASE variant", "CASE unknown"),
            BY_VARIANT.replace("SET result.hits[]", "SET result.other[]"),
            BY_VARIANT.replace("result.hits[1]", "result.hits[2]"),
            BY_VARIANT.replace("result.hits[1]", "result.hits[]"),
            BY_VARIANT.replace("SET chosen =", "SET pigment ="),
            BY_VARIANT.replace("SELECT * FROM", "DELETE FROM"),
            BY_VARIANT.replace("WHERE label = ?'", "WHERE label = ?; DROP TABLE swatches'"),
            BY_VARIANT.replace("queryText ||", "pigment ||"),
            BY_VARIANT.replace("VALUES (pigment, pigment)", "VALUES (pigment)"),
            BY_VARIANT.replace("VALUES (pigment, pigment)", "VALUES (pigment, chosen)"));
    }
}
