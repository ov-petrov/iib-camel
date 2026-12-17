package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopModel.*;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlLoopEnvironmentTest {

    @Test
    void keepsAliasSlotsLexicalAndPreservesRuntimeRebindingAndExecutionOrder() {
        var program = parse("""
                DECLARE box REFERENCE TO Environment;
                CREATE FIELD Environment.Scratch AS box;
                FOR row AS InputRoot.XMLNSC.Grid.Cell[] DO
                  DECLARE box REFERENCE TO box;
                  CREATE FIELD Environment.Second AS box;
                  SET box.Label = COALESCE(row.Title, 'empty');
                  SET Environment.Scratch.Label = box.Label;
                END FOR;
                SET OutputRoot.XMLNSC.Card.Status = box.Label;
                SET box.Label = NULL;
                """);

        var outer = assertInstanceOf(EnvironmentBind.class, program.statements().getFirst());
        assertEquals(new EnvironmentPath(null, List.of()), outer.path());
        var create = assertInstanceOf(EnvironmentCreate.class, program.statements().get(1));
        assertEquals(outer.alias(), create.alias());
        assertEquals(new EnvironmentPath(null, List.of("Scratch")), create.path());
        var loop = assertInstanceOf(ForEach.class, program.statements().get(2));
        var inner = assertInstanceOf(EnvironmentBind.class, loop.body().getFirst());
        assertNotEquals(outer.alias(), inner.alias());
        assertEquals(outer.alias(), inner.path().alias());
        assertEquals(inner.alias(), assertInstanceOf(EnvironmentCreate.class, loop.body().get(1)).alias());
        var assignment = assertInstanceOf(EnvironmentAssign.class, loop.body().get(2));
        assertEquals(new EnvironmentPath(inner.alias(), List.of("Label")), assignment.path());
        assertInstanceOf(Coalesce.class, assignment.value());
        var copy = assertInstanceOf(EnvironmentAssign.class, loop.body().getLast());
        assertEquals(new EnvironmentRead(assignment.path()), copy.value());
        var read = assertInstanceOf(Assign.class, program.statements().get(3));
        assertEquals(new EnvironmentRead(new EnvironmentPath(outer.alias(), List.of("Label"))), read.value());
        assertInstanceOf(NullValue.class, assertInstanceOf(EnvironmentAssign.class, program.statements().getLast()).value());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SET Environment.Item[1] = 'x';",
            "CREATE FIELD Environment.Item AS missing;",
            "CREATE FIELD Environment.Scratch AS row;",
            "SET Environment.Item = Environment.Group.\"Dotted.Name\";",
            "SET Environment.Item = Environment.Group.Value[<];",
            "SET Environment.Item = CARDINALITY(Environment.Entry[]);",
            "DECLARE ref REFERENCE TO Environment; CREATE LASTCHILD OF ref NAME 'Entry';",
            "SET Environment = 'x';"
    })
    void rejectsUnsupportedEnvironmentShapesAtStatementPosition(String statement) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> parse("FOR row AS InputRoot.XMLNSC.Grid.Cell[] DO\n" + statement + "\nEND FOR;"));
        assertTrue(failure.getMessage().startsWith("ESQL 3:"), failure::getMessage);
    }

    private static Program parse(String body) {
        return EsqlLoopParser.parse("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "\nEND; END MODULE;");
    }
}
