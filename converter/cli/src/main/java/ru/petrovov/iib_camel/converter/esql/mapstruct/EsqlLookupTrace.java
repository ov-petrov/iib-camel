package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.AssignString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.DeclareString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentAssign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentBind;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentCreate;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentRead;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Lookup;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.NullValue;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Path;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Variable;

final class EsqlLookupTrace {

    private static final int MAX_REFERENCE_PATHS = 256;
    private static final Origin EMPTY = new Origin(Set.of(), Set.of());

    private record Origin(Set<Lookup> value, Set<Lookup> choice) {

        Origin merge(Origin other) {
            return new Origin(union(value, other.value), union(choice, other.choice));
        }

        Origin guardedBy(Set<Lookup> guards) {
            return new Origin(value, union(choice, guards));
        }

        Set<Lookup> all() {
            return union(value, choice);
        }
    }

    private static final class State {

        private final Map<Path, Origin> output = new LinkedHashMap<>();
        private final Map<String, Origin> locals = new LinkedHashMap<>();
        private final Map<List<String>, Origin> workspace = new LinkedHashMap<>();
        private final Map<String, Set<List<String>>> aliases = new LinkedHashMap<>();
        private final Map<String, Set<Lookup>> aliasGuards = new LinkedHashMap<>();
        private final Set<String> uncertainAliases = new LinkedHashSet<>();

        State copy() {
            var copy = new State();
            copy.output.putAll(output);
            copy.locals.putAll(locals);
            copy.workspace.putAll(workspace);
            copy.aliases.putAll(aliases);
            copy.aliasGuards.putAll(aliasGuards);
            copy.uncertainAliases.addAll(uncertainAliases);
            return copy;
        }

        void merge(State other) {
            other.output.forEach((key, value) -> output.merge(key, value, Origin::merge));
            other.locals.forEach((key, value) -> locals.merge(key, value, Origin::merge));
            other.workspace.forEach((key, value) -> workspace.merge(key, value, Origin::merge));
            other.aliases.forEach((key, value) -> {
                if (uncertainAliases.contains(key) || other.uncertainAliases.contains(key)) {
                    uncertainAliases.add(key);
                    aliases.remove(key);
                } else {
                    var all = union(aliases.getOrDefault(key, Set.of()), value);
                    if (all.size() > MAX_REFERENCE_PATHS) {
                        uncertainAliases.add(key);
                        aliases.remove(key);
                    } else {
                        aliases.put(key, all);
                    }
                }
            });
            other.aliasGuards.forEach((key, value) -> aliasGuards.merge(key, value, EsqlLookupTrace::union));
            uncertainAliases.addAll(other.uncertainAliases);
            uncertainAliases.forEach(aliases::remove);
        }

        Set<List<String>> resolve(EnvironmentPath path) {
            if (path.alias() == null) {
                return Set.of(path.segments());
            }
            var paths = new LinkedHashSet<List<String>>();
            for (var base : aliases.getOrDefault(path.alias(), Set.of())) {
                var full = new ArrayList<>(base);
                full.addAll(path.segments());
                paths.add(List.copyOf(full));
            }
            return paths;
        }

        Set<Lookup> aliasGuards(EnvironmentPath path) {
            return path.alias() == null ? Set.of() : aliasGuards.getOrDefault(path.alias(), Set.of());
        }

        void bind(String name, EnvironmentPath path, Set<Lookup> guards) {
            var targets = resolve(path);
            aliasGuards.put(name, union(guards, aliasGuards(path)));
            if (targets.isEmpty()) {
                uncertainAliases.add(name);
                aliases.remove(name);
            } else {
                uncertainAliases.remove(name);
                aliases.put(name, targets);
            }
        }
    }

    private final Map<Lookup, LinkedHashSet<EsqlLookupPlan.Use>> uses = new LinkedHashMap<>();
    private final Set<Lookup> unresolved = new LinkedHashSet<>();

    static Map<Lookup, List<EsqlLookupPlan.Use>> analyze(List<Statement> statements) {
        var trace = new EsqlLookupTrace();
        var result = trace.walk(statements, new State(), Set.of());
        result.output.forEach((path, value) -> {
            String xml = xmlPath(path);
            value.value().forEach(origin -> trace.use(origin, EsqlLookupPlan.UseKind.XML_VALUE, xml, null));
            value.choice().forEach(origin -> trace.use(origin, EsqlLookupPlan.UseKind.XML_CHOICE, xml, null));
        });
        trace.unresolved.forEach(origin -> trace.use(origin, EsqlLookupPlan.UseKind.UNKNOWN,
                "Связь теряется через динамическую ссылку Environment.", null));
        var immutable = new LinkedHashMap<Lookup, List<EsqlLookupPlan.Use>>();
        trace.uses.forEach((key, value) -> immutable.put(key, List.copyOf(value)));
        return immutable;
    }

    private State walk(List<Statement> statements, State state, Set<Lookup> guards) {
        for (var statement : statements) {
            switch (statement) {
                case Assign assign -> {
                    var value = value(assign.value(), state).guardedBy(guards);
                    state.output.keySet().removeIf(target -> target.root() == assign.target().root()
                            && startsWith(target.segments(), assign.target().segments()));
                    state.output.put(assign.target(), value);
                }
                case DeclareString declaration -> state.locals.put(declaration.symbol(),
                        value(declaration.initial(), state).guardedBy(guards));
                case AssignString assign -> state.locals.put(assign.symbol(),
                        value(assign.value(), state).guardedBy(guards));
                case EnvironmentAssign assign -> writeEnvironment(assign, state, guards);
                case EnvironmentBind bind -> state.bind(bind.alias(), bind.path(), guards);
                case EnvironmentCreate create -> {
                    if (create.alias() != null) {
                        state.bind(create.alias(), create.path(), guards);
                    }
                }
                case Branch branch -> {
                    var accessed = value(branch.left(), state).merge(value(branch.right(), state)).all();
                    accessed.forEach(lookup -> use(lookup, EsqlLookupPlan.UseKind.IF, "", branch.position()));
                    var branchGuards = union(guards, accessed);
                    var onTrue = walk(branch.whenTrue(), state.copy(), branchGuards);
                    var onFalse = walk(branch.whenFalse(), state.copy(), branchGuards);
                    onTrue.merge(onFalse);
                    state = onTrue;
                }
            }
        }
        return state;
    }

    private void writeEnvironment(EnvironmentAssign assign, State state, Set<Lookup> guards) {
        var value = value(assign.value(), state).guardedBy(union(guards, state.aliasGuards(assign.path())));
        var paths = state.resolve(assign.path());
        if (paths.isEmpty()) {
            unresolved.addAll(value.all());
            return;
        }
        for (var path : paths) {
            if (paths.size() == 1) {
                if (assign.value() instanceof NullValue) {
                    var descendants = state.workspace.keySet().stream()
                            .filter(existing -> startsWith(existing, path)).toList();
                    descendants.forEach(existing -> state.workspace.put(existing, value));
                }
                state.workspace.put(path, value);
            } else {
                state.workspace.merge(path, value, Origin::merge);
            }
        }
    }

    private Origin value(Value expression, State state) {
        return switch (expression) {
            case Lookup lookup -> {
                var keyOrigins = new LinkedHashSet<Lookup>();
                for (var key : lookup.keys()) {
                    var sources = value(key.value(), state).all();
                    sources.forEach(input -> use(input, EsqlLookupPlan.UseKind.LOOKUP_KEY,
                            key.column(), lookup.position()));
                    keyOrigins.addAll(sources);
                }
                yield new Origin(Set.of(lookup), keyOrigins);
            }
            case Coalesce coalesce -> value(coalesce.primary(), state);
            case Read read -> read.path().root() == Root.OUTPUT
                    ? state.output.getOrDefault(read.path(), EMPTY) : EMPTY;
            case Variable variable -> state.locals.getOrDefault(variable.symbol(), EMPTY);
            case EnvironmentRead read -> {
                var paths = state.resolve(read.path());
                if (paths.isEmpty()) {
                    state.workspace.values().forEach(origin -> unresolved.addAll(origin.all()));
                }
                var result = EMPTY;
                for (var path : paths) {
                    result = result.merge(state.workspace.getOrDefault(path, EMPTY));
                }
                yield result.guardedBy(state.aliasGuards(read.path()));
            }
            default -> EMPTY;
        };
    }

    private void use(Lookup lookup, EsqlLookupPlan.UseKind kind, String detail, Position position) {
        uses.computeIfAbsent(lookup, ignored -> new LinkedHashSet<>())
                .add(new EsqlLookupPlan.Use(kind, detail, position));
    }

    private static String xmlPath(Path path) {
        return "/" + String.join("/", path.segments().stream()
                .map(segment -> segment.namespace().isEmpty() ? segment.name()
                        : "{" + segment.namespace() + "}" + segment.name())
                .toList());
    }

    private static <T> boolean startsWith(List<T> value, List<T> prefix) {
        return value.size() >= prefix.size() && value.subList(0, prefix.size()).equals(prefix);
    }

    private static <T> Set<T> union(Set<T> left, Set<T> right) {
        if (left.isEmpty()) {
            return right;
        }
        if (right.isEmpty() || left.equals(right)) {
            return left;
        }
        var all = new LinkedHashSet<>(left);
        all.addAll(right);
        return all;
    }
}
