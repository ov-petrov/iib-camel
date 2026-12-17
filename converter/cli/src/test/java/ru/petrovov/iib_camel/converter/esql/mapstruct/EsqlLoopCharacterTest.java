package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLoopModel.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlLoopCharacterTest {

    @Test
    void keepsAssignmentsAndReadsInTheirCharacterAndIntegerSlots() {
        var program = parse("""
                DECLARE first CHARACTER;
                DECLARE size INTEGER 0;
                FOR row AS InputRoot.XMLNSC.Grid.Cell[] DO
                  DECLARE next CHAR COALESCE(row, 'missing');
                  IF next <> '' THEN
                    SET first = next;
                  END IF;
                  SET size = size + 1;
                END FOR;
                IF size > 1 THEN
                  SET Environment.Cache.Value = first;
                END IF;
                SET OutputRoot.XMLNSC.Card.Value = COALESCE(first, 'none');
                SET first = NULL;
                """);

        var first = assertInstanceOf(DeclareCharacter.class, program.statements().getFirst());
        assertInstanceOf(NullValue.class, first.initial());
        var size = assertInstanceOf(DeclareInt.class, program.statements().get(1));
        assertEquals(new IntegerValue(0), size.initial());
        var loop = assertInstanceOf(ForEach.class, program.statements().get(2));
        var next = assertInstanceOf(DeclareCharacter.class, loop.body().getFirst());
        assertNotEquals(first.symbol(), next.symbol());
        assertInstanceOf(Coalesce.class, next.initial());
        var branch = assertInstanceOf(Branch.class, loop.body().get(1));
        assertEquals(new CharacterVariable(next.symbol()), branch.condition().left());
        var copy = assertInstanceOf(AssignCharacter.class, branch.whenTrue().getFirst());
        assertEquals(first.symbol(), copy.symbol());
        assertEquals(new CharacterVariable(next.symbol()), copy.value());
        var increment = assertInstanceOf(AssignInt.class, loop.body().getLast());
        assertEquals(size.symbol(), increment.symbol());
        assertEquals(new Arithmetic(new Variable(size.symbol()), "+", new IntegerValue(1)), increment.value());

        var environment = assertInstanceOf(Branch.class, program.statements().get(3));
        var store = assertInstanceOf(EnvironmentAssign.class, environment.whenTrue().getFirst());
        assertEquals(new CharacterVariable(first.symbol()), store.value());
        var write = assertInstanceOf(Assign.class, program.statements().get(4));
        assertEquals(new Coalesce(new CharacterVariable(first.symbol()), new Text("none")), write.value());
        var clear = assertInstanceOf(AssignCharacter.class, program.statements().getLast());
        assertEquals(first.symbol(), clear.symbol());
        assertInstanceOf(NullValue.class, clear.value());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DECLARE text CHARACTER; DECLARE text CHAR;",
            "DECLARE text CHARACTER; IF text = '' THEN DECLARE text CHARACTER; END IF;",
            "FOR row AS InputRoot.XMLNSC.Grid.Cell[] DO DECLARE text CHARACTER row; END FOR; "
                    + "SET OutputRoot.XMLNSC.Card.Value = text;",
            "DECLARE text CHARACTER; SET text.Value = 'unexpected';",
            "DECLARE text CHARACTER; FOR row AS text.Value[] DO END FOR;"
    })
    void rejectsDuplicateEscapingOrTreeLikeCharacterDeclarations(String body) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(body));
        assertTrue(failure.getMessage().contains("ESQL 2:"), failure::getMessage);
    }

    private static Program parse(String body) {
        return EsqlLoopParser.parse("CREATE COMPUTE MODULE Demo CREATE FUNCTION Main() RETURNS BOOLEAN BEGIN\n"
                + body + "\nEND; END MODULE;");
    }
}
