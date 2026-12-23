package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EsqlMapStructParserTest {

    @Test
    void canonicalizesNamesAndAliasedPathsAndPreservesOrderedStatements() {
        var program = EsqlMapStructParser.parse("""
                DECLARE soap NAMESPACE 'http://schemas.xmlsoap.org/soap/envelope/';
                CREATE COMPUTE MODULE Demo
                  DECLARE src NAMESPACE 'urn:sample:source';
                  CREATE FUNCTION Main() RETURNS BOOLEAN
                  BEGIN
                    DECLARE dst NAMESPACE 'urn:sample:target';
                    DECLARE bodyRef REFERENCE TO InputRoot.XMLNSC.soap:Envelope.soap:Body;
                    DECLARE payloadRef REFERENCE TO bodyRef.src:Request;
                    SET OutputRoot.XMLNSC.dst:Response.Id = payloadRef.src:"Request-ID";
                    IF payloadRef.src:Priority = 'high' THEN
                      SET OutputRoot.XMLNSC.dst:Response.Flag = 'it''s urgent';
                    ELSE
                      SET OutputRoot.XMLNSC.dst:Response.Flag = '';
                    END IF;
                    SET OutputRoot.XMLNSC.dst:Response.Done = 'yes';
                    RETURN TRUE;
                  END;
                END MODULE;
                """);

        assertEquals("Demo", program.moduleName());
        assertEquals(3, program.statements().size());

        Assign first = assertInstanceOf(Assign.class, program.statements().get(0));
        assertEquals(new Position(9, 5), first.position());
        assertEquals(new Path(Root.OUTPUT, List.of(new Segment("urn:sample:target", "Response"),
                new Segment("", "Id"))), first.target());
        assertEquals(new Read(new Path(Root.INPUT, List.of(
                new Segment("http://schemas.xmlsoap.org/soap/envelope/", "Envelope"),
                new Segment("http://schemas.xmlsoap.org/soap/envelope/", "Body"),
                new Segment("urn:sample:source", "Request"),
                new Segment("urn:sample:source", "Request-ID")))), first.value());

        Branch branch = assertInstanceOf(Branch.class, program.statements().get(1));
        assertEquals(new Position(10, 5), branch.position());
        assertEquals(new Text("high"), branch.condition().arguments().getLast());
        assertEquals(new Text("it's urgent"), assertInstanceOf(Assign.class, branch.whenTrue().getFirst()).value());
        assertEquals(new Text(""), assertInstanceOf(Assign.class, branch.whenFalse().getFirst()).value());
        assertEquals(new Text("yes"), assertInstanceOf(Assign.class, program.statements().get(2)).value());
    }

    @Test
    void acceptsNestedIfWithCaseInsensitiveKeywordsAndOrdinaryComments() {
        var program = EsqlMapStructParser.parse(module("""
                if InputRoot.XMLNSC.in.Flag = 'yes' then -- ignore ' . ;
                  /* comment ; ; ' */ IF InputRoot.XMLNSC.in.Other = 'on' THEN
                    sEt OutputRoot.XMLNSC.Result.Value = '-- /* is text */';
                  END IF;
                END IF;
                """));
        Branch outer = assertInstanceOf(Branch.class, program.statements().getFirst());
        Branch inner = assertInstanceOf(Branch.class, outer.whenTrue().getFirst());
        assertTrue(outer.whenFalse().isEmpty());
        assertTrue(inner.whenFalse().isEmpty());
        assertEquals(new Text("-- /* is text */"), assertInstanceOf(Assign.class, inner.whenTrue().getFirst()).value());
    }

    @Test
    void parsesValueAssignmentsAndPreservesTheOrderOfCoalesceArguments() {
        var program = EsqlMapStructParser.parse(module("""
                DECLARE src REFERENCE TO InputRoot.XMLNSC.Item;
                DECLARE dst REFERENCE TO OutputRoot.XMLNSC.Label;
                SET dst.Caption VALUE = COALESCE(src.Data."Short-Name", TRIM(src.Title), '');
                SET dst.Source = 'collector''s item';
                """));
        var assignment = assertInstanceOf(Assign.class, program.statements().getFirst());
        assertTrue(assignment.valueOnly());
        var args = assertInstanceOf(Coalesce.class, assignment.value()).arguments();
        assertEquals(3, args.size());
        var first = assertInstanceOf(Read.class, args.getFirst());
        assertEquals(List.of("Item", "Data", "Short-Name"),
                first.path().segments().stream().map(Segment::name).toList());
        assertEquals(Op.TRIM, assertInstanceOf(Operation.class, args.get(1)).op());
        assertEquals(new Text(""), args.getLast());
        assertEquals(new Text("collector's item"), assertInstanceOf(Assign.class, program.statements().getLast()).value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"COALESCE('one')", "COALESCE('one',)", "COALESCE('first', unknown.Field, '')"})
    void rejectsMalformedOrUnboundFallbacks(String expression) {
        var source = module("SET OutputRoot.XMLNSC.Label.Text = " + expression + ";\n");
        assertThrows(IllegalArgumentException.class, () -> EsqlMapStructParser.parse(source));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CONTAINS('|' || L.Tags || '|', '|' || 'a' || '|')",
            "CONTAINS(',' || X.Tags || ',', ',' || 'a' || ',')",
            "CONTAINS(',' || L.Tags || ',', 'a')"
    })
    void refusesToGuessSemanticsOfOtherContainsPredicates(String predicate) {
        var source = module("SET OutputRoot.XMLNSC.Label.Text = THE(SELECT ITEM L.Title FROM Database.Labels AS L "
                + "WHERE " + predicate + ");\n");
        assertThrows(IllegalArgumentException.class, () -> EsqlMapStructParser.parse(source, true));
    }

    @Test
    void parsesPlainNullAssignmentAsAFieldOperation() {
        var program = EsqlMapStructParser.parse(module("SET OutputRoot.XMLNSC.out.Value = NULL;\n"));
        var assign = assertInstanceOf(Assign.class, program.statements().getFirst());
        assertInstanceOf(NullValue.class, assign.value());
        assertFalse(assign.valueOnly());
    }

    @Test
    void reportsUnsupportedPathAtOriginalPositionWithCrLf() {
        var error = assertThrows(IllegalArgumentException.class, () -> EsqlMapStructParser.parse(
                module("SET OutputRoot.XMLNSC.out.Name[1] = 'x';\n").replace("\n", "\r\n")));
        assertTrue(error.getMessage().contains("3:31"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SET InputRoot.XMLNSC.in.Value = 'x';",
            "SET OutputRoot.XMLNSC.out.Value = OutputRoot.XMLNSC.out.Other;",
            "SET OutputRoot.XMLNSC.out.Value = undeclared.Value;",
            "SET OutputRoot.XMLNSC.undeclared:out.Value = 'x';",
            "SET OutputRoot.XMLNSC.out.Value = InputRoot.SOAP.Body.Request;",
            "SET OutputRoot.XMLNSC.out.Value = InputRoot.XMLNSC.*:Request;",
            "SET OutputRoot.XMLNSC.out.Value VALUE = NULL;",
            "SET OutputRoot.XMLNSC.out.Value = FIELDVALUE(InputRoot.XMLNSC.in.Value);",
            "SET OutputRoot.XMLNSC.out.Value = 'unterminated;",
            "IF 'a' = 'a' THEN RETURN TRUE; END IF;",
            "IF 'a' <> 'a' THEN SET OutputRoot.XMLNSC.out.Value = 'x'; END IF;",
            "RETURN FALSE;",
            "PROPAGATE TO TERMINAL 'out';",
            "/*!{SET OutputRoot.XMLNSC.out.Value = 'x';}!*/",
            "/* not closed"
    })
    void rejectsUnsupportedSyntaxRatherThanIgnoringIt(String statement) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> EsqlMapStructParser.parse(module(statement + "\n")));
        assertTrue(error.getMessage().matches("(?s)ESQL [0-9]+:[0-9]+: .+"), error.getMessage());
    }

    @Test
    void rejectsCaseMismatchedAliasRatherThanSilentlyResolvingIt() {
        String source = module("""
                DECLARE SourceRef REFERENCE TO InputRoot.XMLNSC.Request;
                SET OutputRoot.XMLNSC.Response.Value = sourceRef.Value;
                """);
        var error = assertThrows(IllegalArgumentException.class, () -> EsqlMapStructParser.parse(source));
        assertTrue(error.getMessage().contains("unknown input reference 'sourceRef'"), error.getMessage());
    }

    @Test
    void rejectsTrailingSourceAndDuplicateDeclarations() {
        assertThrows(IllegalArgumentException.class,
                () -> EsqlMapStructParser.parse(module("") + "CREATE COMPUTE MODULE Other END MODULE;"));
        assertThrows(IllegalArgumentException.class, () -> EsqlMapStructParser.parse(module("""
                DECLARE src NAMESPACE 'urn:source';
                DECLARE src REFERENCE TO InputRoot.XMLNSC.Request;
                """)));
    }

    private static String module(String body) {
        return "CREATE COMPUTE MODULE TestModule\nCREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "RETURN TRUE;\nEND;\nEND MODULE;\n";
    }
}
