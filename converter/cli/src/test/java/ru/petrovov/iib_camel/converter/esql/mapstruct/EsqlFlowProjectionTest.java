package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Result;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.DeclareString;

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
        var statements = EsqlMapStructParser.parse(result.payload(), true).statements();
        assertInstanceOf(DeclareString.class, statements.getFirst());
        var assignment = assertInstanceOf(Assign.class, statements.getLast());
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

    @ParameterizedTest
    @ValueSource(strings = {"FALSE", "NULL", "UNKNOWN", "((FALSE))", "/* comment */ NULL"})
    void distinguishesStopFromImplicitOut(String written) {
        var result = project("SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN " + written + ";");
        assertNotNull(result.payload());
        assertTrue(events(result, "RETURN").getFirst().detail().contains("выхода через терминал `out` нет"));
        assertEquals(1, EsqlMapStructParser.parse(result.payload(), true).statements().size());
    }

    @Test
    void reportsImplicitOutForTrueAndConditionalOutForExpression() {
        var immediate = project("SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN /* comment */ ((TRUE));");
        assertTrue(events(immediate, "RETURN").getFirst().detail().contains("Неявный выход через терминал"));
        var evaluated = project("SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN ShouldSend();");
        assertTrue(events(evaluated, "RETURN").getFirst().detail().contains("только если выражение вернёт TRUE"));
        assertEquals(1, EsqlMapStructParser.parse(evaluated.payload(), true).statements().size());
    }

    @Test
    void reportsMissingAndBareReturnWithoutClaimingSuccessfulMapping() {
        var bare = project("SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN;");
        assertNull(bare.payload());
        assertTrue(events(bare, "RETURN").getFirst().detail().contains("BIP2912"));
        var absent = project("IF Check() THEN RETURN FALSE; END IF; SET OutputRoot.XMLNSC.Card.Id = 'x';");
        assertNull(absent.payload());
        assertEquals(List.of("NOT TRUE (Check())"), events(absent, "FALLTHROUGH").getFirst().conditions());
    }

    @Test
    void distinguishesGuardedExceptionFromRemainingMappingAndNeverAssumesFailureTerminal() {
        var result = project("""
                IF EXISTS(InputRoot.SOAP.Body.Fault[]) THEN
                  THROW USER EXCEPTION VALUES('fault');
                END IF;
                SET OutputRoot.XMLNSC.Card.Id = 'x';
                RETURN Check();
                """);
        assertNotNull(result.payload());
        var exception = events(result, "EXCEPTION").getFirst();
        assertEquals(List.of("EXISTS(InputRoot.SOAP.Body.Fault[])"), exception.conditions());
        assertTrue(exception.detail().contains("зависит от обработчиков"));
        assertEquals(List.of("NOT TRUE (EXISTS(InputRoot.SOAP.Body.Fault[]))"),
                events(result, "RETURN").getFirst().conditions());
        assertEquals(1, EsqlMapStructParser.parse(result.payload(), true).statements().size());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
            "PROPAGATE; | терминал `out`",
            "PROPAGATE TO TERMINAL -1; | терминал `failure`",
            "PROPAGATE TO TERMINAL 0; | терминал `out`",
            "PROPAGATE TO TERMINAL 1; | терминал `out1`",
            "PROPAGATE TO TERMINAL 2; | терминал `out2`",
            "PROPAGATE TO TERMINAL 3; | терминал `out3`",
            "PROPAGATE TO TERMINAL (4) DELETE NONE; | терминал `out4`",
            "PROPAGATE TO TERMINAL -2; | не отправляется",
            "PROPAGATE TO TERMINAL 'nowhere'; | не отправляется",
            "PROPAGATE TO TERMINAL 'failure'; | терминал `failure`",
            "PROPAGATE TO TERMINAL Environment.Route; | Динамическое назначение",
            "PROPAGATE TO LABEL 'later'; | Переход к Label",
            "PROPAGATE TO LABEL Environment.Label; | Динамический Label"
    }, delimiter = '|', quoteCharacter = '~')
    void resolvesDocumentedLiteralTerminalsWithoutGuessingDynamicOnes(String route, String meaning) {
        var result = project(route + " SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN TRUE;");
        assertNotNull(result.payload());
        assertTrue(events(result, "EXIT").getFirst().detail().contains(meaning), () -> result.events().toString());
    }

    @Test
    void doesNotCountProvableNoSendWithDeleteNoneAsAnOutputPhase() {
        var result = project("""
                SET OutputRoot.XMLNSC.Card.Id = 'x';
                PROPAGATE TO TERMINAL 'nowhere' DELETE NONE;
                SET OutputRoot.XMLNSC.Card.Id = 'y';
                RETURN TRUE;
                """);
        assertNotNull(result.payload());
        assertEquals(2, EsqlMapStructParser.parse(result.payload(), true).statements().size());
    }

    @Test
    void invalidStaticTargetsAreNotTreatedAsSuccessfulDispatch() {
        var result = project("PROPAGATE TO TERMINAL 'Out1'; SET OutputRoot.XMLNSC.Card.Id = 'x'; RETURN TRUE;");
        assertNull(result.payload());
        assertTrue(events(result, "EXIT").getFirst().detail().contains("вне документированного набора"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXIT", "CONTINUE"})
    void fallsBackToCandidateInventoryWhenHandlerCanChangeControlFlow(String handler) {
        String body = """
                DECLARE %s HANDLER FOR SQLSTATE LIKE 'U%%'
                  BEGIN
                    RESIGNAL;
                  END;
                IF Check() THEN THROW USER EXCEPTION VALUES('exception'); END IF;
                RETURN NULL;
                """.formatted(handler);
        var result = EsqlFlowProjection.review("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "END; END MODULE;");
        assertNull(result.payload());
        var candidates = events(result, "CANDIDATE");
        assertEquals(4, candidates.size());
        assertTrue(candidates.getFirst().statement().contains(handler + " HANDLER"));
        assertTrue(candidates.get(1).statement().contains("RESIGNAL"));
        assertTrue(candidates.get(2).statement().contains("THROW USER EXCEPTION"));
        assertEquals("RETURN NULL;", candidates.getLast().statement());
    }

    @Test
    void identifiesLocalBlockJumpsAsNonTerminalCandidatesAndKeepsQuotedKeywordsOut() {
        var result = EsqlFlowProjection.review("""
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  again: LOOP
                    IF Check() THEN ITERATE again; END IF;
                    LEAVE again;
                  END LOOP again;
                  -- THROW USER EXCEPTION;
                  SET OutputRoot.XMLNSC.Card.Id = 'PROPAGATE; RETURN;';
                  RETURN TRUE;
                END; END MODULE;
                """);
        assertNull(result.payload());
        var candidates = events(result, "CANDIDATE");
        assertEquals(List.of("ITERATE again;", "LEAVE again;", "RETURN TRUE;"),
                candidates.stream().map(Event::statement).toList());
        assertTrue(candidates.getFirst().detail().contains("не терминал узла"));
    }

    @Test
    void routineReturnIsNotConfusedWithMainReturn() {
        var result = EsqlFlowProjection.project("""
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  CALL EmitOther();
                  SET OutputRoot.XMLNSC.Card.Id = 'x';
                  RETURN TRUE;
                END;
                CREATE PROCEDURE EmitOther() BEGIN
                  PROPAGATE TO LABEL 'other';
                  RETURN;
                END;
                END MODULE;
                """);
        assertNotNull(result.payload());
        assertEquals(1, events(result, "RETURN").size());
        var candidates = events(result, "ROUTINE_CANDIDATE");
        assertEquals(List.of("PROPAGATE TO LABEL 'other';", "RETURN;"), candidates.stream().map(Event::statement).toList());
        assertTrue(candidates.getLast().detail().contains("вызывающему ESQL"));
    }

    @Test
    void indexesForwardCallsWithScopeAndNestedRoutineBodies() {
        var result = EsqlFlowProjection.review("""
                BROKER SCHEMA lab.catalog
                PATH lab.helpers;
                CREATE FUNCTION BeforeModule() RETURNS CHARACTER RETURN 'start';
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  CALL gather();
                  CALL lab.catalog.RecordRun();
                  CALL NotInFile();
                  SET OutputRoot.XMLNSC.Card.Id = 'north';
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Gather() BEGIN
                  innerBlock: BEGIN
                    IF TRUE THEN
                      SET Environment.Note = CASE WHEN TRUE THEN 'END; CREATE PROCEDURE Ghost()' ELSE 'n' END;
                    END IF;
                    CALL RecordRun();
                  END innerBlock;
                  RETURN;
                END;
                END MODULE;
                CREATE PROCEDURE RecordRun() BEGIN
                  -- CREATE FUNCTION FalseMatch() RETURNS BOOLEAN RETURN TRUE;
                  RETURN;
                END;
                """);

        assertNotNull(result.payload());
        assertEquals(1, EsqlMapStructParser.parse(result.payload()).statements().size());
        var declarations = events(result, "ROUTINE");
        assertEquals(List.of(3, 12, 22), declarations.stream().map(Event::line).toList());
        assertTrue(declarations.get(1).detail().contains("12:1–20:4"));
        var calls = events(result, "CALL");
        assertTrue(calls.get(0).detail().contains("Gather объявлена в 12:1"));
        assertTrue(calls.get(1).detail().contains("RecordRun объявлена в 22:1"));
        assertTrue(calls.get(2).detail().contains("не определено"));
        assertTrue(events(result, "ROUTINE_CALL").getFirst().detail().contains("RecordRun объявлена в 22:1"));
        assertEquals(1, events(result, "RETURN").size());
    }

    @Test
    void resolvesQualifiedAndUnqualifiedNamesInDifferentScopes() {
        var result = EsqlFlowProjection.review("""
                BROKER SCHEMA lab.catalog
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  CALL RecordRun();
                  CALL lab.catalog.RecordRun();
                  SET OutputRoot.XMLNSC.Card.Id = 'x';
                  RETURN TRUE;
                END;
                CREATE PROCEDURE RecordRun() RETURN;
                END MODULE;
                CREATE PROCEDURE RecordRun()
                  LANGUAGE JAVA EXTERNAL NAME "lab.catalog.Hooks.record";
                """);

        assertNotNull(result.payload());
        assertTrue(events(result, "CALL").get(0).detail().contains("в 9:1"));
        assertTrue(events(result, "CALL").get(1).detail().contains("в 11:1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SET OutputRoot.XMLNSC.Card.Id = Pick();",
            "IF Pick() = 'active' THEN SET OutputRoot.XMLNSC.Card.Id = 'x'; END IF;"
    })
    void reportsRecognizedFunctionWhenItsResultIsNeeded(String statement) {
        var result = EsqlFlowProjection.review("""
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  %s
                  RETURN TRUE;
                END;
                END MODULE;
                CREATE FUNCTION Pick() RETURNS CHARACTER RETURN 'active';
                """.formatted(statement));

        assertNull(result.payload());
        var unsafe = events(result, "UNSAFE").getFirst();
        assertEquals(3, unsafe.line());
        assertTrue(unsafe.statement().contains("Pick объявлена в 7:1"), unsafe::statement);
    }

    @Test
    void refusesToSkipCallIntoThatCouldSupplyMappingValues() {
        var result = project("""
                CALL Pick() INTO value;
                SET OutputRoot.XMLNSC.Card.Id = value;
                RETURN TRUE;
                """);
        assertNull(result.payload());
        assertTrue(events(result, "UNSAFE").getFirst().statement().contains("CALL ... INTO"));
    }

    @Test
    void refusesToSwallowANextRoutineAfterAMissingEnd() {
        var result = EsqlFlowProjection.review("""
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  SET OutputRoot.XMLNSC.Card.Id = 'x';
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Broken() BEGIN
                  RETURN;
                CREATE PROCEDURE AfterBroken() RETURN;
                END MODULE;
                """);
        assertNull(result.payload());
        assertTrue(events(result, "UNSAFE").getFirst().statement().contains("unterminated routine Broken"));
    }

    @Test
    void keepsWorkspaceOperationsInOrderWithoutMistakingThemForPayloadWrites() {
        var result = project("""
                DECLARE scratch REFERENCE TO Environment;
                CREATE FIELD Environment.Cache AS scratch;
                IF InputRoot.XMLNSC.Card.Id = 'yes' THEN
                  SET scratch.Value = 'selected';
                ELSE
                  SET Environment.Cache.Value = 'fallback';
                END IF;
                SET OutputRoot.XMLNSC.Card.Id = scratch.Value;
                RETURN TRUE;
                """);

        assertNotNull(result.payload());
        assertTrue(result.payload().contains("IF InputRoot"));
        assertTrue(result.payload().contains("SET scratch.Value"));
        assertEquals(4, events(result, "WORKSPACE").size());
        assertEquals(1, events(result, "PAYLOAD").size());
    }

    @Test
    void doesNotDropEnvironmentAssignmentsFromUntranslatedWhile() {
        var result = project("""
                WHILE IsReady() DO
                  SET Environment.Cache.Value = 'changed';
                END WHILE;
                SET OutputRoot.XMLNSC.Card.Id = Environment.Cache.Value;
                RETURN TRUE;
                """);

        assertNull(result.payload());
        assertTrue(events(result, "UNSAFE").getFirst().statement().contains("Loop contains"));
    }

    @Test
    void doesNotEraseACallReceivingAnEnvironmentReference() {
        var result = project("""
                DECLARE scratch REFERENCE TO Environment;
                CREATE FIELD Environment.Cache AS scratch;
                CALL FillCache(InputRoot.XMLNSC.Card.Id, scratch);
                SET OutputRoot.XMLNSC.Card.Id = scratch.Value;
                RETURN TRUE;
                """);

        assertNull(result.payload());
        var diagnostic = events(result, "UNSAFE").getFirst();
        assertTrue(diagnostic.statement().contains("ссылка на рабочее дерево Environment"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"IN", "OUT", "INOUT"})
    void distinguishesInputAndWritableCallParameters(String direction) {
        var result = EsqlFlowProjection.project("""
                CREATE COMPUTE MODULE Demo
                CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN
                  DECLARE label CHARACTER 'initial';
                  CALL Visit(label);
                  SET OutputRoot.XMLNSC.Card.Id = label;
                  RETURN TRUE;
                END;
                CREATE PROCEDURE Visit(%s argument CHARACTER) BEGIN RETURN; END;
                END MODULE;
                """.formatted(direction));

        if ("IN".equals(direction)) {
            assertNotNull(result.payload());
        } else {
            assertNull(result.payload());
            assertTrue(events(result, "UNSAFE").getFirst().statement().contains("OUT"));
        }
    }

    private static Result project(String body) {
        return EsqlFlowProjection.project("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "\nEND; END MODULE;");
    }

    private static List<Event> events(Result result, String kind) {
        return result.events().stream().filter(event -> event.kind().equals(kind)).toList();
    }
}
