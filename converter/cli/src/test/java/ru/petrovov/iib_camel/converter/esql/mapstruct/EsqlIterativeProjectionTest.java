package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlIterativeProjectionTest {

    @Test
    void preservesNestedBlocksAndCardinalityWithTheirOriginalCoordinates() {
        var source = module("""
                  DECLARE k INTEGER 1;
                  SET OutputRoot.Properties.Encoding = 0;
                  IF CARDINALITY(InputRoot.XMLNSC.Palette.Color[]) = 0 THEN
                    SET OutputRoot.XMLNSC.Print.Status = 'empty';
                  ELSE
                    REPEAT
                      FOR shade AS InputRoot.XMLNSC.Palette.Color[] DO
                        IF shade.Name = 'blue' THEN
                          SET OutputRoot.XMLNSC.Print.Status = 'match';
                        ELSEIF shade.Name = 'yellow' THEN
                          SET OutputRoot.XMLNSC.Print.Status = 'other';
                        ELSE
                          SET OutputRoot.XMLNSC.Print.Status = 'unknown';
                        END IF;
                      END FOR;
                      SET k = k + 1;
                    UNTIL k > CARDINALITY(InputRoot.XMLNSC.Palette.Color[]) END REPEAT;
                  END IF;
                  RETURN TRUE;
                """);
        var result = EsqlFlowProjection.review(source, true);
        assertNotNull(result.payload(), () -> result.events().toString());
        assertEquals(source.length(), result.payload().length());
        assertTrue(result.payload().contains("DECLARE k INTEGER 1;"));
        assertTrue(result.payload().contains("IF CARDINALITY"));
        assertTrue(result.payload().contains("UNTIL k > CARDINALITY"));
        assertEquals(source.indexOf("FOR shade"), result.payload().indexOf("FOR shade"));
        assertFalse(result.payload().contains("OutputRoot.Properties"));
        var loop = result.events().stream().filter(e -> e.statement().startsWith("REPEAT")).findFirst().orElseThrow();
        assertEquals(List.of("NOT TRUE (CARDINALITY(InputRoot.XMLNSC.Palette.Color[]) = 0)"), loop.conditions());
        assertNull(EsqlFlowProjection.review(source).payload());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROPAGATE TO TERMINAL 'out1';", "RETURN FALSE;", "THROW USER EXCEPTION;",
            "CALL Refresh();", "SET OutputRoot.MQMD.Format = 'X';", "MOVE alias NEXTSIBLING;"})
    void doesNotStripUnsupportedEffectsFromLoopBodies(String effect) {
        var source = module("""
                  FOR shade AS InputRoot.XMLNSC.Palette.Color[] DO
                    %s
                    SET OutputRoot.XMLNSC.Print.Status = 'match';
                  END FOR;
                  RETURN TRUE;
                """.formatted(effect));
        var result = EsqlFlowProjection.review(source, true);
        assertNotNull(result.payload(), () -> result.events().toString());
        assertTrue(result.payload().contains(effect));
        if (effect.startsWith("PROPAGATE") || effect.startsWith("RETURN") || effect.startsWith("THROW")) {
            assertEquals(List.of(effect), result.events().stream().filter(e -> e.kind().equals("CANDIDATE"))
                    .map(Event::statement).toList());
        }
    }

    @Test
    void refusesToBlendPayloadsAcrossSeparateEmissions() {
        var source = module("""
                  FOR shade AS InputRoot.XMLNSC.Palette.Color[] DO
                    SET OutputRoot.XMLNSC.Print.Status = 'match';
                  END FOR;
                  PROPAGATE TO TERMINAL 'out1';
                  SET OutputRoot.XMLNSC.Print.Status = 'other';
                  RETURN TRUE;
                """);
        var result = EsqlFlowProjection.review(source, true);
        assertNull(result.payload());
        assertTrue(result.events().stream().anyMatch(e ->
                "UNSAFE".equals(e.kind()) && e.statement().contains("distinct propagated bodies")));
    }

    @Test
    void refusesMalformedLoopWithoutErasingLaterExitEvidence() {
        var source = module("""
                  REPEAT
                    IF ColorPresent() THEN
                      SET OutputRoot.XMLNSC.Print.Status = 'match';
                    END IF;
                  END REPEAT;
                  RETURN TRUE;
                """);
        var result = EsqlFlowProjection.review(source, true);
        assertNull(result.payload());
        assertTrue(result.events().getFirst().statement().contains("expected UNTIL"));
        assertEquals(List.of("RETURN TRUE;"), result.events().stream().filter(e -> e.kind().equals("CANDIDATE"))
                .map(Event::statement).toList());
    }

    private static String module(String body) {
        return "CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "END; END MODULE;";
    }
}
