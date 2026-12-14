package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Properties;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;

public final class EsqlMapStructBindingFile {

    private static final Set<String> METADATA = Set.of("package", "mapper", "inputType", "outputType");

    private EsqlMapStructBindingFile() {
    }

    public static EsqlMapStructBindings read(Reader reader) throws IOException {
        var properties = new DistinctProperties();
        properties.load(reader);
        var inputs = new HashMap<Path, String>();
        var outputs = new HashMap<Path, String>();
        for (String key : properties.stringPropertyNames()) {
            var value = properties.getProperty(key).strip();
            if (METADATA.contains(key)) {
                continue;
            }
            Root root;
            HashMap<Path, String> destination;
            if (key.startsWith("input.")) {
                root = Root.INPUT;
                destination = inputs;
            } else if (key.startsWith("output.")) {
                root = Root.OUTPUT;
                destination = outputs;
            } else {
                throw new IllegalArgumentException("Unknown binding key: " + key);
            }
            var path = parsePath(root, value);
            if (destination.putIfAbsent(path, key.substring(key.indexOf('.') + 1)) != null) {
                throw new IllegalArgumentException("Duplicate binding path: " + value);
            }
        }
        return new EsqlMapStructBindings(required(properties, "package"), required(properties, "mapper"),
                required(properties, "inputType"), required(properties, "outputType"), inputs, outputs);
    }

    private static String required(Properties properties, String key) {
        var value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing binding key: " + key);
        }
        return value.strip();
    }

    private static Path parsePath(Root root, String text) {
        var segments = new ArrayList<Segment>();
        int cursor = 0;
        while (cursor < text.length()) {
            String namespace = "";
            if (text.charAt(cursor) == '{') {
                int brace = text.indexOf('}', cursor + 1);
                if (brace < 0) {
                    throw invalidPath(text);
                }
                namespace = text.substring(cursor + 1, brace);
                cursor = brace + 1;
            }
            int next = text.indexOf('/', cursor);
            int end = next < 0 ? text.length() : next;
            var name = text.substring(cursor, end);
            if (name.isBlank() || name.chars().anyMatch(Character::isWhitespace)
                    || name.indexOf('{') >= 0 || name.indexOf('}') >= 0 || name.indexOf(':') >= 0) {
                throw invalidPath(text);
            }
            segments.add(new Segment(namespace, name));
            cursor = end + 1;
        }
        if (segments.isEmpty() || text.endsWith("/")) {
            throw invalidPath(text);
        }
        return new Path(root, segments);
    }

    private static IllegalArgumentException invalidPath(String text) {
        return new IllegalArgumentException("Invalid binding path: " + text
                + " (expected XML path {uri}Element/{uri}Child without a leading slash)");
    }

    private static final class DistinctProperties extends Properties {

        @Override
        public synchronized Object put(Object key, Object value) {
            if (containsKey(key)) {
                throw new IllegalArgumentException("Duplicate binding key: " + key);
            }
            return super.put(key, value);
        }
    }
}
