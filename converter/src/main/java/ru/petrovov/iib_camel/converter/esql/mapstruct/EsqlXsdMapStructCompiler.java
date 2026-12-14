package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.SourceVersion;
import javax.xml.namespace.QName;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;

public final class EsqlXsdMapStructCompiler {

    private static final Set<String> SOAP_NAMESPACES = Set.of(
            "http://schemas.xmlsoap.org/soap/envelope/", "http://www.w3.org/2003/05/soap-envelope");
    private static final Set<String> RESTRICTED_IDENTIFIERS = Set.of("var", "yield", "record", "sealed", "permits");

    private EsqlXsdMapStructCompiler() {
    }

    public static void generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                QName targetRoot, String packageName, String mapperName, Path destination,
                                PrintWriter diagnostics) throws Exception {
        if (!SourceVersion.isName(packageName) || !SourceVersion.isIdentifier(mapperName)
                || SourceVersion.isKeyword(mapperName) || RESTRICTED_IDENTIFIERS.contains(mapperName)) {
            throw new IllegalArgumentException("Invalid package or mapper name");
        }
        var program = EsqlMapStructParser.parse(esql);
        var target = destination.toAbsolutePath().normalize();
        if (target.getParent() == null || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Output directory must not already exist: " + destination);
        }
        var parent = Files.createDirectories(target.getParent());
        var staging = Files.createTempDirectory(parent, ".esql-xsd-");
        try {
            var sourceDto = staging.resolve("input");
            var targetDto = staging.resolve("output");
            var source = XsdDtoModel.generate(sourceSchema, sourceRoot, packageName + ".source", sourceDto, diagnostics);
            var result = XsdDtoModel.generate(targetSchema, targetRoot, packageName + ".target", targetDto, diagnostics);

            var resolver = new BindingsResolver(source, result);
            var assigned = new HashSet<List<QName>>();
            resolver.check(program.statements(), assigned, Set.of());
            resolver.checkRequired(assigned);
            var generated = EsqlXsdMapStructGenerator.generate(program, packageName, mapperName,
                    source.javaType(), result.javaType(), resolver.inputs, resolver.outputs);

            var bundle = Files.createDirectory(staging.resolve("bundle"));
            copySources(sourceDto, bundle);
            copySources(targetDto, bundle);
            var mapperDirectory = Files.createDirectories(bundle.resolve(packageName.replace('.', '/')));
            Files.writeString(mapperDirectory.resolve(mapperName + ".java"), generated,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            Files.writeString(bundle.resolve("mapping.properties"), metadata(source, result, packageName, mapperName));
            Files.move(bundle, target);
        } finally {
            deleteTree(staging);
        }
    }

    private static String metadata(Model source, Model target, String packageName, String mapperName) {
        return "inputType=" + escapeProperty(source.javaType()) + "\n"
                + "outputType=" + escapeProperty(target.javaType()) + "\n"
                + "mapper=" + escapeProperty(packageName + "." + mapperName) + "\n"
                + "sourceRoot=" + escapeProperty(source.root().toString()) + "\n"
                + "targetRoot=" + escapeProperty(target.root().toString()) + "\n";
    }

    private static String escapeProperty(String value) {
        var result = new StringBuilder();
        for (char character : value.toCharArray()) {
            switch (character) {
                case '\\' -> result.append("\\\\");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 32 || character > 126) {
                        result.append("\\u%04x".formatted((int) character));
                    } else {
                        result.append(character);
                    }
                }
            }
        }
        return result.toString();
    }

    private static void copySources(Path directory, Path target) throws IOException {
        try (var files = Files.walk(directory)) {
            for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
                var destination = target.resolve(directory.relativize(file));
                Files.createDirectories(destination.getParent());
                Files.copy(file, destination);
            }
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private static final class BindingsResolver {

        private final Model source;
        private final Model target;
        private final Map<EsqlMapping.Path, EsqlXsdMapStructGenerator.Field> inputs = new HashMap<>();
        private final Map<EsqlMapping.Path, EsqlXsdMapStructGenerator.Field> outputs = new HashMap<>();
        private final Map<List<QName>, Position> writes = new HashMap<>();

        BindingsResolver(Model source, Model target) {
            this.source = source;
            this.target = target;
        }

        void check(List<Statement> statements, Set<List<QName>> assigned,
                   Set<EsqlMapping.Path> knownInputValues) {
            for (var statement : statements) {
                if (statement instanceof Assign assign) {
                    var path = resolve(assign.target(), assign.position());
                    writes.put(path, assign.position());
                    if (read(assign.value(), assign.position(), knownInputValues)) {
                        assigned.add(path);
                    } else {
                        assigned.remove(path);
                    }
                } else if (statement instanceof Branch branch) {
                    read(branch.left(), branch.position(), knownInputValues);
                    read(branch.right(), branch.position(), knownInputValues);
                    var whenTrue = new HashSet<>(assigned);
                    var whenFalse = new HashSet<>(assigned);
                    var thenValues = new HashSet<>(knownInputValues);
                    addRead(branch.left(), thenValues);
                    addRead(branch.right(), thenValues);
                    check(branch.whenTrue(), whenTrue, thenValues);
                    check(branch.whenFalse(), whenFalse, knownInputValues);
                    whenTrue.retainAll(whenFalse);
                    assigned.clear();
                    assigned.addAll(whenTrue);
                }
            }
        }

        void checkRequired(Set<List<QName>> assigned) {
            var requiredChildren = new HashSet<List<QName>>();
            for (var entry : target.fields().entrySet()) {
                var path = entry.getKey();
                var steps = entry.getValue().steps();
                for (int i = 0; i < steps.size(); i++) {
                    if (steps.get(i).required()) {
                        requiredChildren.add(path.subList(0, i + 2));
                    }
                }
            }
            requiredChildren.stream().sorted(Comparator.comparingInt(List<QName>::size)
                            .thenComparing(Object::toString))
                    .filter(child -> {
                        var parent = child.subList(0, child.size() - 1);
                        boolean parentMayExist = parent.size() == 1
                                || writes.keySet().stream().anyMatch(path -> startsWith(path, parent));
                        return parentMayExist && assigned.stream().noneMatch(path -> startsWith(path, child));
                    }).findFirst().ifPresent(path -> {
                        var position = writes.getOrDefault(path, new Position(1, 1));
                        throw error(position, "Required target XSD field or container is not definitely set: " + path);
                    });
        }

        private static boolean startsWith(List<QName> path, List<QName> prefix) {
            return path.size() >= prefix.size() && path.subList(0, prefix.size()).equals(prefix);
        }

        private boolean read(Value value, Position position, Set<EsqlMapping.Path> knownInputValues) {
            if (value instanceof Text) {
                return true;
            }
            var path = ((Read) value).path();
            if (path.root() != Root.INPUT) {
                throw error(position, "Only input paths may be read in XSD mode");
            }
            resolve(path, position);
            return inputs.get(path).required() || knownInputValues.contains(path);
        }

        private static void addRead(Value value, Set<EsqlMapping.Path> paths) {
            if (value instanceof Read read) {
                paths.add(read.path());
            }
        }

        private List<QName> resolve(EsqlMapping.Path path, Position position) {
            boolean input = path.root() == Root.INPUT;
            var model = input ? source : target;
            var qnames = new ArrayList<QName>();
            for (var segment : path.segments()) {
                qnames.add(new QName(segment.namespace(), segment.name()));
            }
            if (input && isSoapPayloadPath(qnames, model.root())) {
                qnames.subList(0, 2).clear();
            }
            var field = model.fields().get(qnames);
            if (field == null) {
                throw error(position, "Unbound " + path.root() + " XSD path: " + qnames);
            }
            var steps = field.steps().stream().map(step -> new EsqlXsdMapStructGenerator.Step(
                    step.getter(), step.setter(), step.javaType(), step.required())).toList();
            (input ? inputs : outputs).put(path, new EsqlXsdMapStructGenerator.Field(steps, field.required()));
            return List.copyOf(qnames);
        }

        private static boolean isSoapPayloadPath(List<QName> names, QName root) {
            if (names.size() < 3 || names.getFirst().equals(root)) {
                return false;
            }
            var envelope = names.get(0);
            var body = names.get(1);
            return SOAP_NAMESPACES.contains(envelope.getNamespaceURI())
                    && envelope.getLocalPart().equals("Envelope")
                    && body.equals(new QName(envelope.getNamespaceURI(), "Body"))
                    && names.get(2).equals(root);
        }

        private static IllegalArgumentException error(Position position, String detail) {
            return new IllegalArgumentException("ESQL %d:%d: %s".formatted(position.line(), position.column(), detail));
        }
    }
}
