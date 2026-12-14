package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopModel.*;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlLoopParserTest {

    @Test
    void keepsLastSelectorOnItsOwnSegmentAndScopesEachRow() {
        var program = parse("""
                DECLARE ns NAMESPACE 'urn:sample';
                DECLARE groupRef REFERENCE TO OutputRoot.XMLNSC.ns:Report;
                FOR class AS InputRoot.XMLNSC.ns:Source.ns:"sample-item"[] DO
                  CREATE LASTCHILD OF groupRef NAMESPACE ns NAME 'Group';
                  DECLARE groupRef REFERENCE TO groupRef.ns:Group[<].ns:Row;
                  SET groupRef.ns:Value = class.ns:Label;
                END FOR;
                SET groupRef.ns:Title = 'It''s done';
                RETURN FALSE;
                """);
        var outer = assertInstanceOf(Bind.class, program.statements().getFirst());
        var loop = assertInstanceOf(ForEach.class, program.statements().get(1));
        assertEquals(new Position(4, 1), loop.position());
        assertEquals(Root.INPUT, loop.collection().root());
        assertNull(loop.collection().symbol());
        assertEquals(new Step(new Segment("urn:sample", "sample-item"), Selection.ALL),
                loop.collection().steps().getLast());
        var create = assertInstanceOf(Append.class, loop.body().getFirst());
        assertEquals(new Segment("urn:sample", "Group"), create.child());
        assertEquals(outer.symbol(), create.parent().symbol());
        var inner = assertInstanceOf(Bind.class, loop.body().get(1));
        assertNotEquals(outer.symbol(), inner.symbol());
        assertEquals(outer.symbol(), inner.target().symbol());
        assertEquals(Selection.LAST, inner.target().steps().getFirst().index());
        assertNull(inner.target().steps().getLast().index());
        var write = assertInstanceOf(Assign.class, loop.body().getLast());
        assertEquals(inner.symbol(), write.target().symbol());
        assertEquals(loop.item(), assertInstanceOf(Read.class, write.value()).path().symbol());
        var title = assertInstanceOf(Assign.class, program.statements().getLast());
        assertEquals(outer.symbol(), title.target().symbol());
        assertEquals(new Text("It's done"), title.value());
    }

    @Test
    void retainsTheOneBasedIndexIncrementAndPostcondition() {
        var program = parse("""
                DECLARE src REFERENCE TO InputRoot.XMLNSC.Grid;
                IF CARDINALITY(src.Cell[]) = 0 THEN
                  SET OutputRoot.XMLNSC.Report.State = 'empty';
                ELSE
                  DECLARE cursorPos INTEGER 1;
                  DECLARE total INTEGER CARDINALITY(src.Cell[]);
                  REPEAT
                    SET OutputRoot.XMLNSC.Report.State = src.Cell[cursorPos];
                    SET cursorPos = cursorPos + 1;
                  UNTIL cursorPos > total
                  END REPEAT;
                END IF;
                """);
        var branch = assertInstanceOf(Branch.class, program.statements().getLast());
        assertInstanceOf(Cardinality.class, branch.condition().left());
        assertEquals(new IntegerValue(0), branch.condition().right());
        var counter = assertInstanceOf(DeclareInt.class, branch.whenFalse().getFirst());
        var total = assertInstanceOf(DeclareInt.class, branch.whenFalse().get(1));
        var loop = assertInstanceOf(Repeat.class, branch.whenFalse().getLast());
        var write = assertInstanceOf(Assign.class, loop.body().getFirst());
        var source = assertInstanceOf(Read.class, write.value()).path();
        var cursor = new Variable(counter.symbol());
        assertEquals(new IntegerValue(1), counter.initial());
        assertEquals(new At(cursor), source.steps().getLast().index());
        var update = assertInstanceOf(AssignInt.class, loop.body().getLast());
        assertEquals(counter.symbol(), update.symbol());
        assertEquals(new Arithmetic(cursor, "+", new IntegerValue(1)), update.value());
        assertEquals(cursor, loop.until().left());
        assertEquals(">", loop.until().operator());
        assertEquals(new Variable(total.symbol()), loop.until().right());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RETURN FALSE;", "PROPAGATE TO TERMINAL 'out1';", "CALL Change();",
            "SET OutputRoot.MQMD.Format = 'X';", "SET source.Value = 'X';", "LEAVE;", "THROW USER EXCEPTION;"})
    void rejectsUnsupportedEffectsAtTheirSourceLine(String statement) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse("""
                FOR source AS InputRoot.XMLNSC.Grid.Cell[] DO
                  %s
                END FOR;
                RETURN TRUE;
                """.formatted(statement)));
        assertTrue(failure.getMessage().startsWith("ESQL 3:"), failure::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "FOR row AS InputRoot.XMLNSC.Grid.Cell DO END FOR;",
            "FOR row AS InputRoot.XMLNSC.Grid.Cell[] DO END FOR; SET OutputRoot.XMLNSC.R.V = row.V;",
            "REPEAT DECLARE x INTEGER 3; UNTIL x > 2 END REPEAT;",
            "DECLARE x INTEGER 1; DECLARE x INTEGER 2;",
            "DECLARE x INTEGER CARDINALITY(InputRoot.XMLNSC.Grid.Cell[].Node[]);",
            "DECLARE x INTEGER 9223372036854775808;",
            "SET OutputRoot.XMLNSC.R.V = InputRoot.XMLNSC.Grid.Cell[];",
            "SET OutputRoot.XMLNSC.R.V = InputRoot.XMLNSC.Grid.Cell[missing];",
            "RETURN TRUE; SET OutputRoot.XMLNSC.R.V = 'late';"
    })
    void rejectsAmbiguousOrOutOfScopeReferencesAndUnreachableWrites(String statement) {
        assertThrows(IllegalArgumentException.class, () -> parse(statement));
    }

    private static Program parse(String body) {
        return EsqlLoopParser.parse("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "\nEND; END MODULE;");
    }
}
