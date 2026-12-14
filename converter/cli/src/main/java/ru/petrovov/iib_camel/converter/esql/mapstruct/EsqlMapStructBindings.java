package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import javax.lang.model.SourceVersion;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;

public record EsqlMapStructBindings(
        String packageName, String mapperName, String inputType, String outputType,
        Map<Path, String> inputAccessors, Map<Path, String> outputProperties) {

    private static final Set<String> INVALID_TYPE_NAMES = Set.of("var", "yield", "record", "sealed", "permits");

    public EsqlMapStructBindings {
        requireQualifiedName(packageName, "package", false);
        requireIdentifier(mapperName, "mapper");
        if (INVALID_TYPE_NAMES.contains(mapperName)) {
            throw new IllegalArgumentException("Invalid mapper name: " + mapperName);
        }
        requireQualifiedName(inputType, "input type", true);
        requireQualifiedName(outputType, "output type", true);
        inputAccessors = normalized(inputAccessors, Root.INPUT);
        outputProperties = normalized(outputProperties, Root.OUTPUT);
        if (outputProperties.isEmpty()) {
            throw new IllegalArgumentException("At least one output property is required");
        }
    }

    private static void requireQualifiedName(String value, String label, boolean type) {
        if (value == null || !SourceVersion.isName(value) || (type && !value.contains("."))) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
        if (type && INVALID_TYPE_NAMES.contains(value.substring(value.lastIndexOf('.') + 1))) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
    }

    private static void requireIdentifier(String value, String label) {
        if (value == null || !SourceVersion.isIdentifier(value) || SourceVersion.isKeyword(value)) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
    }

    private static Map<Path, String> normalized(Map<Path, String> paths, Root root) {
        var members = new HashSet<String>();
        for (var entry : paths.entrySet()) {
            var path = entry.getKey();
            var member = entry.getValue();
            if (path == null || path.root() != root || path.segments().isEmpty()
                    || path.segments().stream().anyMatch(s -> s.namespace() == null
                            || s.name() == null || s.name().isBlank())) {
                throw new IllegalArgumentException("Invalid " + root + " binding path: " + path);
            }
            requireIdentifier(member, root + " DTO member");
            if (!members.add(member)) {
                throw new IllegalArgumentException("Duplicate " + root + " DTO member: " + member);
            }
        }
        var result = new LinkedHashMap<Path, String>();
        paths.entrySet().stream().sorted(Comparator.comparing(Map.Entry::getValue))
                .forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return Collections.unmodifiableMap(result);
    }
}
