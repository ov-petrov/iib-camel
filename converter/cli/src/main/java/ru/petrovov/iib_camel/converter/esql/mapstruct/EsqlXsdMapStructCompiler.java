package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Model;

import javax.lang.model.SourceVersion;
import javax.xml.namespace.QName;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

public final class EsqlXsdMapStructCompiler {

    private static final Set<String> SOAP_NAMESPACES = Set.of(
            "http://schemas.xmlsoap.org/soap/envelope/", "http://www.w3.org/2003/05/soap-envelope");
    private static final Set<String> RESTRICTED_IDENTIFIERS = Set.of("var", "yield", "record", "sealed", "permits");

    private EsqlXsdMapStructCompiler() {
    }

    public static void generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                QName targetRoot, String packageName, String mapperName, Path destination,
                                PrintWriter diagnostics) throws Exception {
        generate(esql, sourceSchema, targetSchema, sourceRoot, targetRoot, packageName, mapperName, destination,
                diagnostics, false);
    }

    public static EsqlLookupPlan generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                          QName targetRoot, String packageName, String mapperName, Path destination,
                                          PrintWriter diagnostics, boolean payloadMode) throws Exception {
        return generate(esql, sourceSchema, targetSchema, sourceRoot, targetRoot, packageName, mapperName, destination,
                diagnostics, payloadMode, false);
    }

    public static EsqlLookupPlan generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                          QName targetRoot, String packageName, String mapperName, Path destination,
                                          PrintWriter diagnostics, boolean payloadMode, boolean iterative) throws Exception {
        return generate(esql, sourceSchema, targetSchema, sourceRoot, targetRoot, packageName, mapperName, destination,
                diagnostics, payloadMode ? new EsqlRoutineExpansion.Expanded(esql) : null, iterative);
    }

    public static EsqlLookupPlan generate(String esql, Path sourceSchema, Path targetSchema, QName sourceRoot,
                                          QName targetRoot, String packageName, String mapperName, Path destination,
                                          PrintWriter diagnostics, EsqlRoutineExpansion.Expanded expanded,
                                          boolean iterative) throws Exception {
        boolean payloadMode = expanded != null;
        if (!SourceVersion.isName(packageName) || !SourceVersion.isIdentifier(mapperName)
                || SourceVersion.isKeyword(mapperName) || RESTRICTED_IDENTIFIERS.contains(mapperName)) {
            throw new IllegalArgumentException("Invalid package or mapper name");
        }
        if (iterative && !payloadMode) {
            throw new IllegalArgumentException("List and loop mapping requires --split-flow");
        }
        var loopProgram = iterative ? EsqlLoopParser.parse(esql, expanded) : null;
        var program = iterative ? loopProgram.prefix() : payloadMode ? EsqlMapStructParser.parsePayload(esql, expanded)
                : EsqlMapStructParser.parse(esql);
        var lookups = program == null ? new EsqlLookupPlan(packageName + "." + mapperName + "LookupRepository", List.of())
                : EsqlLookupPlan.build(program, packageName, mapperName);
        var target = destination.toAbsolutePath().normalize();
        if (target.getParent() == null || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Output directory must not already exist: " + destination);
        }
        var parent = Files.createDirectories(target.getParent());
        var staging = Files.createTempDirectory(parent, ".esql-xsd-");
        try {
            var sourceDto = staging.resolve("input");
            var targetDto = staging.resolve("output");
            var source = XsdDtoModel.generate(sourceSchema, sourceRoot, packageName + ".source", sourceDto,
                    diagnostics, iterative);
            var result = XsdDtoModel.generate(targetSchema, targetRoot, packageName + ".target", targetDto,
                    diagnostics, iterative);

            String generated;
            Set<String> environmentKeys;
            if (program == null) {
                environmentKeys = new LinkedHashSet<>();
                generated = EsqlLoopGenerator.generate(loopProgram, packageName, mapperName, source, result,
                        environmentKeys);
            } else {
                var resolver = new BindingsResolver(source, result, payloadMode);
                var assigned = new HashSet<List<QName>>();
                resolver.check(program.statements(), assigned, Set.of());
                if (!iterative) {
                    resolver.checkRequired(assigned);
                }
                environmentKeys = resolver.environmentKeys;
                var loops = iterative ? new EsqlLoopGenerator.Continuation(loopProgram, source, result,
                        environmentKeys, resolver.environment) : null;
                generated = EsqlXsdMapStructGenerator.generate(program, packageName, mapperName,
                        source.javaType(), result.javaType(), resolver.inputs, resolver.outputs,
                        resolver.copies, !environmentKeys.isEmpty(), lookups, loops);
            }

            var bundle = Files.createDirectory(staging.resolve("bundle"));
            copySources(sourceDto, bundle);
            copySources(targetDto, bundle);
            var mapperDirectory = Files.createDirectories(bundle.resolve(packageName.replace('.', '/')));
            Files.writeString(mapperDirectory.resolve(mapperName + ".java"), generated,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            if (!lookups.hooks().isEmpty()) {
                Files.writeString(mapperDirectory.resolve(lookups.simpleName() + ".java"), lookups.repositorySource(),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
            }
            Files.writeString(bundle.resolve("mapping.properties"),
                    metadata(source, result, packageName, mapperName, environmentKeys, lookups, iterative));
            Files.move(bundle, target);
            return lookups;
        } finally {
            deleteTree(staging);
        }
    }

    private static String metadata(Model source, Model target, String packageName, String mapperName,
                                   Set<String> environmentKeys, EsqlLookupPlan lookups, boolean iterative) {
        var parameters = new StringBuilder();
        if (iterative) {
            parameters.append("payloadProfile=iterative\n");
        }
        int index = 0;
        for (String key : environmentKeys) {
            parameters.append("environment.").append(index++).append('=').append(escapeProperty(key)).append('\n');
        }
        if (!lookups.hooks().isEmpty()) {
            parameters.append("lookupRepository=").append(escapeProperty(lookups.repositoryType())).append('\n');
        }
        return "inputType=" + escapeProperty(source.javaType()) + "\n"
                + "outputType=" + escapeProperty(target.javaType()) + "\n"
                + "mapper=" + escapeProperty(packageName + "." + mapperName) + "\n"
                + "sourceRoot=" + escapeProperty(source.root().toString()) + "\n"
                + "targetRoot=" + escapeProperty(target.root().toString()) + "\n" + parameters;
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

    static void copySources(Path directory, Path target) throws IOException {
        try (var files = Files.walk(directory)) {
            for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
                var destination = target.resolve(directory.relativize(file));
                Files.createDirectories(destination.getParent());
                Files.copy(file, destination);
            }
        }
    }

    static void deleteTree(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    static final class EnvironmentFacts {
        private static final int MAX_ALTERNATIVES = 256;

        private final Map<String, Set<String>> aliases = new HashMap<>();
        private final Set<String> written = new HashSet<>();
        private final Set<String> present = new HashSet<>();
        private final Set<String> existing = new HashSet<>();

        EnvironmentFacts copy() {
            var copy = new EnvironmentFacts();
            copy.aliases.putAll(aliases);
            copy.written.addAll(written);
            copy.present.addAll(present);
            copy.existing.addAll(existing);
            return copy;
        }

        void merge(EnvironmentFacts other, Position position) {
            written.retainAll(other.written);
            present.retainAll(other.present);
            existing.retainAll(other.existing);
            aliases.keySet().retainAll(other.aliases.keySet());
            aliases.replaceAll((slot, paths) -> {
                var alternatives = new LinkedHashSet<>(paths);
                alternatives.addAll(other.aliases.get(slot));
                if (alternatives.size() > MAX_ALTERNATIVES) {
                    throw BindingsResolver.error(position, "Too many possible Environment reference targets");
                }
                return alternatives;
            });
        }

        Set<String> keys(EnvironmentPath path, Position position) {
            String suffix = String.join(".", path.segments());
            if (path.alias() == null) {
                return Set.of(suffix);
            }
            var bases = aliases.get(path.alias());
            if (bases == null) {
                throw BindingsResolver.error(position, "Environment reference is not bound on all paths");
            }
            var keys = new LinkedHashSet<String>();
            for (var base : bases) {
                keys.add(base.isEmpty() ? suffix : suffix.isEmpty() ? base : base + "." + suffix);
            }
            return keys;
        }

        void bind(String alias, EnvironmentPath path, Position position, Set<String> environmentKeys) {
            var targets = keys(path, position);
            targets.stream().filter(key -> !key.isEmpty() && !existing.contains(key) && !written(key))
                    .forEach(environmentKeys::add);
            aliases.put(alias, targets);
            noteExisting(targets);
        }

        void create(String alias, EnvironmentPath path, Position position) {
            var targets = keys(path, position);
            if (alias != null) {
                aliases.put(alias, targets);
            }
            noteExisting(targets);
        }

        private void noteExisting(Set<String> targets) {
            if (targets.size() == 1) {
                String key = targets.iterator().next();
                if (!key.isEmpty()) {
                    existing.add(key);
                    for (int i = key.indexOf('.'); i >= 0; i = key.indexOf('.', i + 1)) {
                        existing.add(key.substring(0, i));
                    }
                }
            }
        }

        boolean written(String key) {
            return written.contains(key);
        }

        void write(EnvironmentPath path, Position position, boolean nonNull) {
            var targets = keys(path, position);
            if (targets.contains("")) {
                throw BindingsResolver.error(position, "Cannot assign the Environment root");
            }
            if (targets.size() == 1) {
                written.addAll(targets);
                if (nonNull) {
                    present.addAll(targets);
                    noteExisting(targets);
                }
            }
            if (!nonNull) {
                for (String target : targets) {
                    present.removeIf(key -> key.equals(target) || key.startsWith(target + "."));
                    existing.removeIf(key -> key.equals(target) || key.startsWith(target + "."));
                }
            }
        }

        void delete(EnvironmentPath path, Position position) {
            var targets = keys(path, position);
            write(path, position, false);
            if (targets.size() == 1) {
                String target = targets.iterator().next();
                aliases.values().removeIf(paths -> paths.stream()
                        .allMatch(key -> key.equals(target) || key.startsWith(target + ".")));
            }
        }

        void refine(Value value, Position position) {
            if (value instanceof EnvironmentRead read) {
                var targets = keys(read.path(), position);
                if (targets.size() == 1) {
                    present.addAll(targets);
                }
            }
        }
    }

    private static final class BindingsResolver {

        private final Model source;
        private final Model target;
        private final boolean payloadMode;
        private final Set<String> environmentKeys = new LinkedHashSet<>();
        private EnvironmentFacts environment = new EnvironmentFacts();
        private Map<String, Boolean> characterLocals = new HashMap<>();
        private final Map<Assign, XsdSubtreeCopy> copies = new HashMap<>();
        private final Map<EsqlMapping.Path, EsqlXsdMapStructGenerator.Field> inputs = new HashMap<>();
        private final Map<EsqlMapping.Path, EsqlXsdMapStructGenerator.Field> outputs = new HashMap<>();
        private final Map<List<QName>, Position> writes = new HashMap<>();

        BindingsResolver(Model source, Model target, boolean payloadMode) {
            this.payloadMode = payloadMode;
            this.source = source;
            this.target = target;
        }

        void check(List<Statement> statements, Set<List<QName>> assigned,
                   Set<EsqlMapping.Path> knownInputValues) {
            var outerLocals = Set.copyOf(characterLocals.keySet());
            for (var statement : statements) {
                if (statement instanceof Assign assign) {
                    if (payloadMode && !assign.valueOnly() && assign.value() instanceof Read read
                        && read.path().root() == Root.INPUT
                            && !target.fields().containsKey(names(assign.target()))) {
                        copySubtree(assign, read.path(), assigned, knownInputValues);
                    } else {
                        checkScalar(assign, assigned, knownInputValues);
                    }
                } else if (statement instanceof EsqlMapping.AssignRow row) {
                    read(row.lookup(), row.position(), knownInputValues, assigned);
                } else if (statement instanceof DeclareString declaration) {
                    if (characterLocals.containsKey(declaration.symbol())) {
                        throw error(declaration.position(), "Duplicate CHARACTER local: " + declaration.symbol());
                    }
                    boolean present = read(declaration.initial(), declaration.position(), knownInputValues, assigned);
                    characterLocals.put(declaration.symbol(), present);
                } else if (statement instanceof AssignString assign) {
                    characterLocal(assign.symbol(), assign.position());
                    boolean present = read(assign.value(), assign.position(), knownInputValues, assigned);
                    characterLocals.put(assign.symbol(), present);
                } else if (statement instanceof EnvironmentBind bind) {
                    environment.bind(bind.alias(), bind.path(), bind.position(), environmentKeys);
                } else if (statement instanceof EnvironmentCreate create) {
                    environment.create(create.alias(), create.path(), create.position());
                } else if (statement instanceof EnvironmentAssign assign) {
                    if (assign.value() instanceof NullValue) {
                        environment.delete(assign.path(), assign.position());
                    } else {
                        boolean present = read(assign.value(), assign.position(), knownInputValues, assigned);
                        environment.write(assign.path(), assign.position(), present);
                    }
                } else if (statement instanceof Branch branch) {
                    read(branch.condition(), branch.position(), knownInputValues, assigned);
                    var whenTrue = new HashSet<>(assigned);
                    var whenFalse = new HashSet<>(assigned);
                    var thenValues = new HashSet<>(knownInputValues);
                    var otherwise = environment.copy();
                    var otherwiseLocals = new HashMap<>(characterLocals);
                    if (branch.condition().op() == EsqlMapping.Op.EQUAL
                        || branch.condition().op() == EsqlMapping.Op.IS_NOT_NULL) {
                        for (var argument : branch.condition().arguments()) {
                            addRead(argument, thenValues);
                            assumeNonNullLocal(argument);
                            environment.refine(argument, branch.position());
                        }
                    }
                    check(branch.whenTrue(), whenTrue, thenValues);
                    var onMatch = environment;
                    var onMatchLocals = characterLocals;
                    environment = otherwise;
                    characterLocals = otherwiseLocals;
                    check(branch.whenFalse(), whenFalse, knownInputValues);
                    environment.merge(onMatch, branch.position());
                    characterLocals.replaceAll((symbol, present) -> present && onMatchLocals.get(symbol));
                    whenTrue.retainAll(whenFalse);
                    assigned.clear();
                    assigned.addAll(whenTrue);
                }
            }
            characterLocals.keySet().retainAll(outerLocals);
        }

        private boolean characterLocal(String symbol, Position position) {
            var present = characterLocals.get(symbol);
            if (present == null) {
                throw error(position, "Unknown CHARACTER local: " + symbol);
            }
            return present;
        }

        private void assumeNonNullLocal(Value value) {
            if (value instanceof Variable local) {
                characterLocals.put(local.symbol(), true);
            }
        }

        private void checkScalar(Assign assign, Set<List<QName>> assigned, Set<EsqlMapping.Path> knownInputValues) {
            var path = resolve(assign.target(), assign.position());
            if (assign.value() instanceof NullValue && !EsqlFieldMappings.requiredParents(outputs.get(assign.target()))) {
                throw error(assign.position(), "Cannot preserve optional XML parents when removing a field");
            }
            boolean present = read(assign.value(), assign.position(), knownInputValues, assigned);
            writes.put(path, assign.position());
            if (present) {
                assigned.add(path);
            } else {
                assigned.remove(path);
            }
        }

        private void copySubtree(Assign assign, EsqlMapping.Path input, Set<List<QName>> assigned,
                                 Set<EsqlMapping.Path> knownInputValues) {
            var from = names(input);
            var to = names(assign.target());
            var copy = XsdSubtreeCopy.bind(assign, input, source, from, target, to);
            copies.put(assign, copy);
            assigned.removeIf(path -> startsWith(path, to));
            for (var field : copy.fields()) {
                checkScalar(field, assigned, knownInputValues);
                var binding = inputs.get(((Read) field.value()).path());
                var path = names(field.target());
                for (int depth = copy.outputDepth(); depth < path.size() - 1; depth++) {
                    int inputDepth = depth - copy.outputDepth() + copy.inputDepth();
                    boolean present = binding.steps().subList(0, inputDepth).stream()
                            .allMatch(EsqlXsdMapStructGenerator.Step::required);
                    if (present) {
                        assigned.add(path.subList(0, depth + 1));
                    } else if (depth == 0) {
                        throw error(assign.position(), "Cannot copy an optional subtree onto the document root");
                    }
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

        private boolean read(Value value, Position position, Set<EsqlMapping.Path> knownInputValues,
                             Set<List<QName>> assigned) {
            if (value instanceof Text) {
                return true;
            }
            if (value instanceof EsqlMapping.Operation operation) {
                var args = operation.arguments();
                if (operation.op() == EsqlMapping.Op.CHOICE) {
                    read(args.getFirst(), position, knownInputValues, assigned);
                    return read(args.get(1), position, knownInputValues, assigned)
                        & read(args.get(2), position, knownInputValues, assigned);
                }
                boolean present = true;
                for (var argument : args) {
                    present &= read(argument, position, knownInputValues, assigned);
                }
                return present;
            }
            if (value instanceof NullValue || value instanceof EsqlMapping.RowRead) {
                return false;
            }
            if (value instanceof Variable local) {
                return characterLocal(local.symbol(), position);
            }
            if (value instanceof EnvironmentRead read) {
                var keys = environment.keys(read.path(), position);
                if (keys.contains("")) {
                    throw error(position, "Cannot read the Environment root as a scalar");
                }
                keys.stream().filter(key -> !environment.written(key)).forEach(environmentKeys::add);
                return environment.present.containsAll(keys);
            }
            if (value instanceof Lookup lookup) {
                for (var key : lookup.keys()) {
                    read(key.value(), lookup.position(), knownInputValues, assigned);
                }
                return false;
            }
            if (value instanceof Coalesce coalesce) {
                boolean present = false;
                for (var argument : coalesce.arguments()) {
                    present |= read(argument, position, knownInputValues, assigned);
                }
                return present;
            }
            var path = ((Read) value).path();
            var names = resolve(path, position);
            if (path.root() == Root.OUTPUT) {
                if (!payloadMode || !writes.containsKey(names)) {
                    throw error(position, "Output read requires a previous payload write: " + names);
                }
                return assigned.contains(names);
            }
            return inputs.get(path).required() || knownInputValues.contains(path);
        }

        private static void addRead(Value value, Set<EsqlMapping.Path> paths) {
            if (value instanceof Read read && read.path().root() == Root.INPUT) {
                paths.add(read.path());
            }
        }

        private List<QName> names(EsqlMapping.Path path) {
            var qnames = new ArrayList<QName>();
            for (var segment : path.segments()) {
                qnames.add(new QName(segment.namespace(), segment.name()));
            }
            if (path.root() == Root.INPUT && isSoapPayloadPath(qnames, source.root())) {
                qnames.subList(0, 2).clear();
            }
            return List.copyOf(qnames);
        }

        private List<QName> resolve(EsqlMapping.Path path, Position position) {
            boolean input = path.root() == Root.INPUT;
            var model = input ? source : target;
            var qnames = names(path);
            var field = model.fields().get(qnames);
            if (field == null) {
                throw error(position, "Unbound " + path.root() + " XSD path: " + qnames);
            }
            (input ? inputs : outputs).put(path, EsqlXsdMapStructGenerator.Field.from(field));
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
