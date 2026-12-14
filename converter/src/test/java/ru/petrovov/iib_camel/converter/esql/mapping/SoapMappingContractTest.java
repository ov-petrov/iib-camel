package ru.petrovov.iib_camel.converter.esql.mapping;

import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.factory.Mappers;
import org.w3c.dom.Document;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.append;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.assertXml;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.child;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.fixture;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.matches;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.parseXml;

public class SoapMappingContractTest {

    static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    static final String SOURCE = "urn:example:sample";
    static final String TARGET = "urn:example:card";

    private final SampleMapper mapper = Mappers.getMapper(SampleMapper.class);

    public record Sample(String code, String mode, String label) {
    }

    public record Card(String id, String color, String caption) {
    }

    @ParameterizedTest
    @ValueSource(strings = {"day", "night", "absent"})
    void mapsSoapBodyToCard(String scenario) throws Exception {
        assertMapsSoapBodyToCard(scenario, mapper::map);
    }

    @Test
    void rejectsPayloadWithSameLocalNameInAnotherNamespace() throws Exception {
        assertRejectsWrongNamespace(mapper::map);
    }

    static void assertMapsSoapBodyToCard(String scenario, Function<Sample, Card> map) throws Exception {
        var input = fixture("soap/" + scenario + "/input.xml");
        var expected = fixture("soap/" + scenario + "/expected.xml");

        assertXml(expected, mapDocument(input, map));
    }

    static void assertRejectsWrongNamespace(Function<Sample, Card> map) throws Exception {
        var input = parseXml("""
                <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                  <s:Body><Sample xmlns="urn:example:other"><Code>A1</Code><Mode>DAY</Mode></Sample></s:Body>
                </s:Envelope>
                """);
        assertThrows(IllegalArgumentException.class, () -> mapDocument(input, map));
    }

    private static Document mapDocument(Document input, Function<Sample, Card> map) {
        var envelope = input.getDocumentElement();
        if (!matches(envelope, SOAP, "Envelope")) {
            throw new IllegalArgumentException("Expected SOAP 1.1 envelope");
        }
        var body = child(envelope, SOAP, "Body", true);
        var payload = child(body, SOURCE, "Sample", true);
        var label = child(payload, SOURCE, "Label", false);
        var sample = new Sample(
                child(payload, SOURCE, "Code", true).getTextContent(),
                child(payload, SOURCE, "Mode", true).getTextContent(),
                label == null ? null : label.getTextContent());
        var card = map.apply(sample);

        var result = input.getImplementation().createDocument(TARGET, "Card", null);
        var root = result.getDocumentElement();
        append(root, TARGET, "Id", card.id());
        append(root, TARGET, "Color", card.color());
        if (card.caption() != null) {
            append(root, TARGET, "Caption", card.caption());
        }
        return result;
    }
}
