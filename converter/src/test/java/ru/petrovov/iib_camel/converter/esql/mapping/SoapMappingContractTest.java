package ru.petrovov.iib_camel.converter.esql.mapping;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.factory.Mappers;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.diff.ComparisonResult;
import org.xmlunit.diff.ComparisonType;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SoapMappingContractTest {

    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String SOURCE = "urn:example:sample";
    private static final String TARGET = "urn:example:card";

    private final SampleMapper mapper = Mappers.getMapper(SampleMapper.class);

    @ParameterizedTest
    @ValueSource(strings = {"day", "night", "absent"})
    void mapsSoapBodyToCard(String scenario) throws Exception {
        var input = fixture(scenario + "/input.xml");
        var expected = fixture(scenario + "/expected.xml");

        var actual = map(input);
        var diff = DiffBuilder.compare(expected).withTest(actual)
                .ignoreElementContentWhitespace()
                .checkForIdentical()
                .withDifferenceEvaluator((comparison, result) ->
                        comparison.getType() == ComparisonType.NAMESPACE_PREFIX ? ComparisonResult.EQUAL : result)
                .build();
        assertFalse(diff.hasDifferences(), diff::toString);
    }

    @Test
    void rejectsPayloadWithSameLocalNameInAnotherNamespace() throws Exception {
        var xml = """
                <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
                  <s:Body><Sample xmlns="urn:example:other"><Code>A1</Code><Mode>DAY</Mode></Sample></s:Body>
                </s:Envelope>
                """;
        var input = parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> map(input));
    }

    private Document map(Document input) {
        var envelope = input.getDocumentElement();
        if (!matches(envelope, SOAP, "Envelope")) {
            throw new IllegalArgumentException("Expected SOAP 1.1 envelope");
        }
        var body = child(envelope, SOAP, "Body", true);
        var payload = child(body, SOURCE, "Sample", true);
        var label = child(payload, SOURCE, "Label", false);
        var sample = new SampleMapper.Sample(
                child(payload, SOURCE, "Code", true).getTextContent(),
                child(payload, SOURCE, "Mode", true).getTextContent(),
                label == null ? null : label.getTextContent());
        var card = mapper.map(sample);

        var result = input.getImplementation().createDocument(TARGET, "Card", null);
        var root = result.getDocumentElement();
        append(root, "Id", card.id());
        append(root, "Color", card.color());
        if (card.caption() != null) {
            append(root, "Caption", card.caption());
        }
        return result;
    }

    private static Element child(Element parent, String namespace, String name, boolean required) {
        Element found = null;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && matches(element, namespace, name)) {
                if (found != null) {
                    throw new IllegalArgumentException("Duplicate " + name);
                }
                found = element;
            }
        }
        if (required && found == null) {
            throw new IllegalArgumentException("Missing " + name);
        }
        return found;
    }

    private static boolean matches(Element element, String namespace, String name) {
        return name.equals(element.getLocalName()) && namespace.equals(element.getNamespaceURI());
    }

    private static void append(Element parent, String name, String value) {
        var element = parent.getOwnerDocument().createElementNS(TARGET, name);
        element.setTextContent(value);
        parent.appendChild(element);
    }

    private static Document fixture(String name) throws Exception {
        try (var stream = SoapMappingContractTest.class.getResourceAsStream("/esql/mapping/soap/" + name)) {
            assertNotNull(stream, name);
            return parse(stream);
        }
    }

    private static Document parse(InputStream input) throws Exception {
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory.newDocumentBuilder().parse(input);
    }
}
