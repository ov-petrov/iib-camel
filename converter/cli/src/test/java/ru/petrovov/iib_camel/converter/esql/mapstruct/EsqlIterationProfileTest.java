package ru.petrovov.iib_camel.converter.esql.mapstruct;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsqlIterationProfileTest {

    @Test
    void recognizesStatementsAndTheCardinalityFunction() {
        assertTrue(EsqlIterationProfile.applies("BEGIN FOR item AS InputRoot.XMLNSC.List.Item[] DO END FOR; END;"));
        assertTrue(EsqlIterationProfile.applies("BEGIN work: REPEAT CALL Work(); UNTIL TRUE END REPEAT work; END;"));
        assertTrue(EsqlIterationProfile.applies("IF CARDINALITY(ref.Name[]) = 0 THEN END IF;"));
        assertTrue(EsqlIterationProfile.applies(
                "BEGIN CREATE LASTCHILD OF OutputRoot.XMLNSC.Document.Rows NAME 'Row'; END;"));
    }

    @Test
    void ignoresKeywordsInXmlNamesStringsAndComments() {
        assertFalse(EsqlIterationProfile.applies("""
                BEGIN
                  -- REPEAT UNTIL TRUE;
                  SET OutputRoot.XMLNSC.Message.p:REPEAT = 'FOR item AS list[] DO';
                  SET OutputRoot.XMLNSC.Message.CARDINALITY = 'ordinary field';
                  SET OutputRoot.XMLNSC.Message."FOR" = 'quoted field';
                END;
                """));
    }
}
