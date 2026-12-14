package ru.petrovov.iib_camel.converter.esql.mapping;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.diff.ComparisonResult;
import org.xmlunit.diff.ComparisonType;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class XmlMappingContract {

    private XmlMappingContract() {
    }

    static void assertXml(Document expected, Document actual) {
        var diff = DiffBuilder.compare(expected).withTest(actual)
                .ignoreElementContentWhitespace()
                .checkForIdentical()
                .withDifferenceEvaluator((comparison, result) ->
                        comparison.getType() == ComparisonType.NAMESPACE_PREFIX ? ComparisonResult.EQUAL : result)
                .build();
        assertFalse(diff.hasDifferences(), diff::toString);
    }

    static Element child(Element parent, String namespace, String name, boolean required) {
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

    static boolean matches(Element element, String namespace, String name) {
        var namespaceUri = element.getNamespaceURI();
        return name.equals(element.getLocalName()) && namespace.equals(namespaceUri == null ? "" : namespaceUri);
    }

    static Element append(Element parent, String namespace, String name, String value) {
        var element = parent.getOwnerDocument().createElementNS(namespace, name);
        element.setTextContent(value);
        parent.appendChild(element);
        return element;
    }

    static Document fixture(String name) throws Exception {
        try (var stream = resource(name)) {
            return parse(stream);
        }
    }

    static String fixtureText(String name) throws Exception {
        try (var stream = resource(name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static Document parseXml(String xml) throws Exception {
        return parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static InputStream resource(String name) {
        var stream = XmlMappingContract.class.getResourceAsStream("/esql/mapping/" + name);
        assertNotNull(stream, name);
        return stream;
    }

    private static Document parse(InputStream input) throws Exception {
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory.newDocumentBuilder().parse(input);
    }
}
