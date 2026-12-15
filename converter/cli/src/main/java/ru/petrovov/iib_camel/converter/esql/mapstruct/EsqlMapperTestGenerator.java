package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapperTestOracle.Plan;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapperTestOracle.Sample;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Field;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Step;

import javax.xml.namespace.QName;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import static ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.literal;

final class EsqlMapperTestGenerator {

    record Fixture(String name, String inputXml, String expectedXml) {
    }

    private static final int FIELDS_PER_METHOD = 48;
    private static final int XML_CHUNK_SIZE = 8_000;

    private final StringBuilder code = new StringBuilder();
    private final Model input;
    private final Model output;

    private EsqlMapperTestGenerator(Model input, Model output) {
        this.input = input;
        this.output = output;
    }

    static void write(Path bundle, String packageName, String mapperName, Model input, Model output,
                      Map<String, Plan> plans, List<Fixture> fixtures) throws IOException {
        var directory = Files.createDirectories(bundle.resolve("tests").resolve(packageName.replace('.', '/')));
        var generator = new EsqlMapperTestGenerator(input, output);
        Files.writeString(directory.resolve(mapperName + "Test.java"),
                generator.render(packageName, mapperName, plans, fixtures));
    }

    private String render(String packageName, String mapperName, Map<String, Plan> plans, List<Fixture> fixtures) {
        code.append("package ").append(packageName).append(";\n\n")
                .append("import org.junit.jupiter.api.Test;\n");
        if (!fixtures.isEmpty()) {
            code.append("""
                    import jakarta.xml.bind.JAXBContext;
                    import jakarta.xml.bind.JAXBElement;
                    import org.w3c.dom.Document;
                    import org.w3c.dom.Node;
                    import org.xml.sax.InputSource;
                    import org.xmlunit.builder.DiffBuilder;
                    import org.xmlunit.diff.ComparisonResult;
                    import org.xmlunit.diff.ComparisonType;

                    import javax.xml.XMLConstants;
                    import javax.xml.namespace.QName;
                    import javax.xml.parsers.DocumentBuilderFactory;
                    import javax.xml.transform.dom.DOMResult;
                    import javax.xml.transform.dom.DOMSource;
                    import java.io.StringReader;
                    """);
        }
        code.append("\nimport static org.junit.jupiter.api.Assertions.*;\n\n")
                .append("class ").append(mapperName).append("Test {\n\n")
                .append("    private final ").append(mapperName).append(" mapper = new ").append(mapperName)
                .append("Impl();\n");
        plans.forEach((entryPoint, plan) -> {
            var samples = plan.samples().stream().filter(sample -> !sample.expected().isEmpty()).toList();
            if (samples.isEmpty() && (!entryPoint.equals("mapDraft") || fixtures.isEmpty())) {
                code.append("""

                            @Test
                            @org.junit.jupiter.api.Disabled("No automatic assertions. Supply an independent example.")
                            void %sNeedsExample() {
                                fail("Add expected values for this phase");
                            }
                        """.formatted(entryPoint));
            }
            for (var sample : samples) {
                sample(entryPoint, sample);
            }
        });
        if (!fixtures.isEmpty()) {
            xmlTests(fixtures);
        }
        return code.append("}\n").toString();
    }

    private void sample(String entryPoint, Sample sample) {
        String name = entryPoint + Character.toUpperCase(sample.name().charAt(0)) + sample.name().substring(1);
        var helpers = new StringBuilder();
        code.append("\n    @Test\n    void ").append(name).append("() {\n")
                .append("        var input = new ").append(input.javaType()).append("();\n");
        fields(name, sample.inputs(), true, helpers);
        code.append("\n        var actual = mapper.").append(entryPoint).append("(input);\n")
                .append("        assertNotNull(actual);\n");
        fields(name, sample.expected(), false, helpers);
        code.append("    }\n").append(helpers);
    }

    private void fields(String name, Map<Field, String> values, boolean setup, StringBuilder helpers) {
        var entries = new ArrayList<>(values.entrySet());
        String root = setup ? "input" : "actual";
        for (int start = 0; start < entries.size(); start += FIELDS_PER_METHOD) {
            var body = code;
            if (entries.size() > FIELDS_PER_METHOD) {
                String method = name + (setup ? "Setup" : "Check") + (1 + start / FIELDS_PER_METHOD);
                code.append("        ").append(method).append('(').append(root).append(");\n");
                body = helpers.append("\n    private static void ").append(method).append('(')
                        .append((setup ? input : output).javaType()).append(' ').append(root).append(") {\n");
            }
            var aliases = new LinkedHashMap<String, String>();
            for (var entry : entries.subList(start, Math.min(start + FIELDS_PER_METHOD, entries.size()))) {
                field(body, aliases, root, setup, entry.getKey(), entry.getValue());
            }
            if (body == helpers) {
                body.append("    }\n");
            }
        }
    }

    private static void field(StringBuilder body, Map<String, String> aliases, String root, boolean setup,
                              Field field, String value) {
        var steps = field.steps();
        String parent = root;
        String path = root;
        for (var step : steps.subList(0, steps.size() - 1)) {
            if (setup && value == null && !step.required()) {
                break;
            }
            path += "." + step.getter() + "()";
            if (!aliases.containsKey(path)) {
                String alias = root + (aliases.size() + 1);
                aliases.put(path, alias);
                if (setup) {
                    body.append("        if (").append(parent).append('.').append(step.getter())
                            .append("() == null) {\n            ").append(parent).append('.')
                            .append(step.setter()).append("(new ").append(step.javaType()).append("());\n")
                            .append("        }\n");
                }
                body.append("        var ").append(alias).append(" = ")
                        .append(read(parent, step, !setup)).append(";\n");
            }
            parent = aliases.get(path);
        }
        var leaf = steps.getLast();
        if (setup && value != null) {
            body.append("        ").append(parent).append('.').append(leaf.setter()).append('(')
                    .append(typed(leaf, value)).append(");\n");
        } else if (!setup) {
            String check = value == null ? "assertNull(" : "assertEquals(" + typed(leaf, value) + ", ";
            body.append("        ").append(check).append(read(parent, leaf, true)).append(", ")
                    .append(literal(path + "." + leaf.getter() + "()")).append(");\n");
        }
    }

    private static String read(String parent, Step step, boolean guard) {
        String prefix = guard && !parent.equals("actual") ? parent + " == null ? null : " : "";
        return prefix + parent + "." + step.getter() + "()";
    }

    private static String typed(Step step, String value) {
        String text = literal(value);
        String type = switch (step.javaType()) {
            case "int" -> "Integer";
            case "boolean" -> "Boolean";
            case "long" -> "Long";
            case "byte" -> "Byte";
            case "short" -> "Short";
            case "float" -> "Float";
            case "double" -> "Double";
            default -> step.javaType();
        };
        return switch (type) {
            case "java.lang.String" -> text;
            case "java.math.BigInteger", "java.math.BigDecimal" -> "new " + type + "(" + text + ")";
            default -> type + ".valueOf(" + text + ")";
        };
    }

    private void xmlTests(List<Fixture> fixtures) {
        int number = 0;
        for (var fixture : fixtures) {
            code.append("""

                        @Test
                        @org.junit.jupiter.api.DisplayName(%s)
                        void mapDraftXml%d() throws Exception {
                            assertXmlMapping(
                                    %s,
                                    %s);
                        }
                    """.formatted(literal(fixture.name()), ++number, xml(fixture.inputXml()), xml(fixture.expectedXml())));
        }
        code.append("""

                    private void assertXmlMapping(String inputXml, String expectedXml) throws Exception {
                        var reader = JAXBContext.newInstance(%1$s.class).createUnmarshaller();
                        reader.setEventHandler(event -> false);
                        var input = reader.unmarshal(new DOMSource(parse(inputXml)), %1$s.class);
                        assertEquals(%2$s, input.getName());

                        var result = mapper.mapDraft(input.getValue());
                        assertNotNull(result);
                        var actual = new DOMResult();
                        var writer = JAXBContext.newInstance(%3$s.class).createMarshaller();
                        writer.marshal(new JAXBElement<>(%4$s, %3$s.class, result), actual);

                        var diff = DiffBuilder.compare(parse(expectedXml)).withTest(actual.getNode())
                                .withNodeFilter(node -> !indentation(node))
                                .checkForIdentical()
                                .withDifferenceEvaluator((comparison, resultType) ->
                                        comparison.getType() == ComparisonType.NAMESPACE_PREFIX
                                                ? ComparisonResult.EQUAL : resultType)
                                .build();
                        assertFalse(diff.hasDifferences(), diff::toString);
                    }

                    private static boolean indentation(Node node) {
                        if (node.getNodeType() != Node.TEXT_NODE) {
                            return false;
                        }
                        if (node.getNodeValue().isEmpty()) {
                            return true;
                        }
                        if (!node.getNodeValue().trim().isEmpty()) {
                            return false;
                        }
                        for (var child = node.getParentNode().getFirstChild(); child != null; child = child.getNextSibling()) {
                            if (child.getNodeType() == Node.ELEMENT_NODE) {
                                return true;
                            }
                        }
                        return false;
                    }

                    private static Document parse(String xml) throws Exception {
                        var factory = DocumentBuilderFactory.newDefaultNSInstance();
                        factory.setCoalescing(true);
                        factory.setIgnoringComments(true);
                        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
                        var parser = factory.newDocumentBuilder();
                        parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
                        return parser.parse(new InputSource(new StringReader(xml)));
                    }
                """.formatted(input.javaType(), qname(input.root()), output.javaType(), qname(output.root())));
    }

    private static String xml(String text) {
        if (!text.isEmpty() && text.charAt(0) == 0xfeff) {
            text = text.substring(1);
        }
        if (text.length() <= XML_CHUNK_SIZE) {
            return literal(text);
        }
        var chunks = new StringJoiner(",\n                        ", "String.join(\"\",\n                        ", ")");
        for (int i = 0; i < text.length(); i += XML_CHUNK_SIZE) {
            chunks.add(literal(text.substring(i, Math.min(i + XML_CHUNK_SIZE, text.length()))));
        }
        return chunks.toString();
    }

    private static String qname(QName name) {
        return "new QName(" + literal(name.getNamespaceURI()) + ", " + literal(name.getLocalPart()) + ")";
    }
}
