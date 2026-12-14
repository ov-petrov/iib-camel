package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Result;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlFlowProjectionTest {

    @Test
    void preservesPositionsAndIgnoresKeywordsInStringsNamesAndComments() {
        var source = "\uFEFF" + """
                BROKER SCHEMA demo.notes
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  -- PROPAGATE TO TERMINAL 'phantom';
                  DECLARE ignored CHARACTER 'it''s; END IF;';
                  IF InputRoot.XMLNSC.Sample."THEN" = 'then' THEN
                    /* END IF; */ PROPAGATE TO LABEL 'north;west';
                  ELSEIF IsPriority() THEN
                    PROPAGATE TO TERMINAL Environment.Route;
                  ELSE
                    CALL RecordChoice();
                  END IF;
                  SET OutputRoot.XMLNSC.Copy.Value = 'PROPAGATE; END;';
                  RETURN TRUE;
                END;
                CREATE PROCEDURE RecordChoice() BEGIN
                  WHILE TRUE DO
                    SET OutputRoot.Properties.Encoding = 0;
                  END WHILE;
                END;
                END MODULE;
                """.replace("\n", "\r\n");

        var result = EsqlFlowProjection.project(source);
        assertNotNull(result.payload());
        assertEquals(source.length(), result.payload().length());
        var exits = events(result, "EXIT");
        assertEquals(2, exits.size());
        assertEquals("PROPAGATE TO LABEL 'north;west';", exits.getFirst().statement());
        assertEquals(7, exits.getFirst().line());
        assertEquals(19, exits.getFirst().column());
        String first = "InputRoot.XMLNSC.Sample.\"THEN\" = 'then'";
        assertEquals(List.of(first), exits.getFirst().conditions());
        assertEquals(List.of("NOT TRUE (" + first + ")", "IsPriority()"), exits.getLast().conditions());
        assertEquals(List.of("NOT TRUE (" + first + ")", "NOT TRUE (IsPriority())"),
                events(result, "CALL").getFirst().conditions());
        assertEquals(1, events(result, "ROUTINE").size());
        var assignment = assertInstanceOf(Assign.class,
                EsqlMapStructParser.parse(result.payload()).statements().getFirst());
        assertEquals(13, assignment.position().line());
        assertEquals(3, assignment.position().column());
    }

    @Test
    void tracksTheRemainingPathAfterNestedManualReturns() {
        var result = project("""
                IF IsFirst() THEN
                  IF IsSecond() THEN
                    PROPAGATE TO TERMINAL 'out2';
                    RETURN FALSE;
                  END IF;
                ELSE
                  RETURN FALSE;
                END IF;
                SET OutputRoot.XMLNSC.Card.Id = 'north';
                RETURN TRUE;
                """);
        assertNotNull(result.payload());
        var conditions = List.of("IsFirst()", "NOT TRUE (IsSecond())");
        assertEquals(conditions, events(result, "PAYLOAD").getFirst().conditions());
        assertEquals(conditions, events(result, "RETURN").getLast().conditions());
        assertEquals(1, EsqlMapStructParser.parse(result.payload()).statements().size());
    }

    @Test
    void extractsOnlyTheSurvivingElseAfterAnEarlyExit() {
        var result = project("""
                IF IsFirst() THEN
                  PROPAGATE TO TERMINAL 'out3';
                  RETURN FALSE;
                ELSE
                  SET OutputRoot.XMLNSC.Card.Id = 'south';
                END IF;
                RETURN TRUE;
                """);
        assertNotNull(result.payload());
        assertEquals(List.of("NOT TRUE (IsFirst())"), events(result, "PAYLOAD").getFirst().conditions());
        assertEquals(1, EsqlMapStructParser.parse(result.payload()).statements().size());
    }

    @Test
    void warnsIfTheImplicitExitMightHaveNoBody() {
        var result = project("""
                SET OutputRoot.XMLNSC.Card.Id = 'south';
                IF IsFirst() THEN PROPAGATE TO TERMINAL 'out3'; END IF;
                RETURN TRUE;
                """);
        assertNotNull(result.payload());
        assertEquals(1, events(result, "MANUAL").size());
        assertEquals(events(result, "RETURN").getFirst().line(), events(result, "MANUAL").getFirst().line());
    }

    @Test
    void keepsHeaderLoopsOutOfTheMapper() {
        var result = project("""
                WHILE HasHeader() DO
                  SET OutputRoot.Properties.Encoding = 0;
                  CALL NextHeader();
                END WHILE;
                SET OutputRoot.XMLNSC.Card.Id = 'south';
                RETURN TRUE;
                """);
        assertNotNull(result.payload());
        assertEquals(List.of("WHILE (HasHeader())"), events(result, "HEADER").getFirst().conditions());
        assertEquals(1, EsqlMapStructParser.parse(result.payload()).statements().size());
    }

    @Test
    void splitsPassthroughHeadersAndAnExplicitLastExit() {
        var result = project("""
                DECLARE hdr REFERENCE TO OutputRoot.HTTPResponseHeader;
                SET hdr.Topic = 'x';
                SET OutputRoot.XMLNSC = InputRoot.XMLNSC;
                PROPAGATE TO TERMINAL 'out2';
                DELETE FIELD OutputRoot.HTTPResponseHeader;
                SET OutputRoot.XMLNSC.Copy.Key = InputRoot.XMLNSC.Card.Key;
                PROPAGATE TO LABEL 'done';
                RETURN FALSE;
                """);
        assertNotNull(result.payload());
        assertEquals(3, events(result, "HEADER").size());
        assertEquals(1, events(result, "PASSTHROUGH").size());
        assertEquals(2, events(result, "EXIT").size());
        assertEquals("RETURN FALSE;", events(result, "RETURN").getFirst().statement());
        assertFalse(result.payload().contains("PROPAGATE"));
        assertEquals(1, EsqlMapStructParser.parse(result.payload(), true).statements().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SET OutputRoot.XMLNSC = InputRoot.XMLNSC; PROPAGATE DELETE NONE;",
            "SET OutputRoot.XMLNSC.A.X = 'x'; PROPAGATE;",
            "SET OutputRoot.XMLNSC.A.X = 'x'; IF IsFirst() THEN RETURN TRUE; END IF;",
            "DELETE FIELD OutputRoot.XMLNSC.A;",
            "WHILE HasItem() DO SET OutputRoot.XMLNSC.A.X = 'x'; END WHILE;",
            "IF IsFirst() THEN SET OutputRoot.XMLNSC.A.Y = 'q'; RETURN FALSE; END IF;"
    })
    void doesNotBlendSeparatePayloadsOrIgnoreUnsupportedEdits(String prefix) {
        var result = project(prefix + " SET OutputRoot.XMLNSC.A.Y = 'r'; RETURN TRUE;");
        assertNull(result.payload());
        assertFalse(events(result, "UNSAFE").isEmpty());
    }

    @Test
    void reportsRoutingOnlyWithoutInventingAnEmptyMapper() {
        var result = project("PROPAGATE TO TERMINAL 'out3'; RETURN FALSE;");
        assertNull(result.payload());
        assertEquals(1, events(result, "EXIT").size());
        assertEquals(1, events(result, "UNSAFE").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CALL Wrong('oops);", "/* unterminated", "/*!{ CALL F(); }!*/", "IF Check() THEN CALL F();",
            "CALL Work() SET OutputRoot.XMLNSC.A.X = 'q'; RETURN TRUE;"
    })
    void rejectsMalformedOrExecutableTrivia(String statement) {
        var failure = assertThrows(IllegalArgumentException.class, () -> project(statement));
        assertTrue(failure.getMessage().contains("ESQL "));
    }

    private static Result project(String body) {
        return EsqlFlowProjection.project("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "\nEND; END MODULE;");
    }

    private static List<Event> events(Result result, String kind) {
        return result.events().stream().filter(event -> event.kind().equals(kind)).toList();
    }
}
