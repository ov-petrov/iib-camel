package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlDraftPlanner.Region;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;
import ru.petrovov.iib_camel.runtime_lite.xsd.XsdDtoModel.Field;

import java.util.*;
import java.util.function.Function;

final class EsqlMapperTestOracle {

    record Sample(String name, Map<Field, String> inputs, Map<Field, String> expected) {
    }

    record Plan(List<Sample> samples, List<String> exclusions) {
    }

    private static final int MAX_VARIANTS = 32;
    private static final String STRING = "java.lang.String";

    private final Function<Path, Field> binding;
    private final Map<Field, String> present = new LinkedHashMap<>();
    private final Map<Field, String> missing = new LinkedHashMap<>();
    private final Map<Field, String> empty = new LinkedHashMap<>();
    private final List<Map<Field, String>> variants = new ArrayList<>();
    private final List<Field> flags = new ArrayList<>();
    private final List<LocatedWrite> assignments = new ArrayList<>();
    private final Set<Assign> observable = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> exclusions = new LinkedHashSet<>();

    private record LocatedWrite(Assign assign, String location) {
    }

    private EsqlMapperTestOracle(Function<Path, Field> binding) {
        this.binding = binding;
    }

    static Plan plan(List<Region> regions, Function<Path, Field> binding) {
        return new EsqlMapperTestOracle(binding).plan(regions);
    }

    private Plan plan(List<Region> regions) {
        var statements = new ArrayList<Statement>();
        for (var region : regions) {
            if (region.manual()) {
                exclusions.add("ESQL " + region.location() + ": вручную, " + region.construct());
            } else {
                statements.addAll(region.statements());
                region.statements().forEach(statement -> collect(statement, region.location()));
            }
        }
        var samples = new ArrayList<Sample>();
        sample(samples, statements, "allPresent", present);
        sample(samples, statements, "allMissing", missing);
        sample(samples, statements, "emptyStrings", empty);
        for (int bit = 0; (1L << bit) < flags.size(); bit++) {
            var inputs = new LinkedHashMap<>(present);
            for (int i = 0; i < flags.size(); i++) {
                inputs.put(flags.get(i), Boolean.toString(((i >> bit) & 1) != 0));
            }
            sample(samples, statements, "distinctFlags" + bit, inputs);
        }
        int n = 0;
        for (var overrides : variants) {
            var inputs = new LinkedHashMap<>(present);
            inputs.putAll(overrides);
            sample(samples, statements, "alternative" + ++n, inputs);
        }
        for (var write : assignments) {
            if (!observable.contains(write.assign())) {
                exclusions.add("ESQL " + write.location() + ": SET перезаписан или ветка не выполнена");
            }
        }
        var covered = new LinkedHashSet<Field>();
        samples.forEach(sample -> covered.addAll(sample.expected().keySet()));
        var checked = new ArrayList<Sample>();
        for (var sample : samples) {
            var expected = new LinkedHashMap<>(sample.expected());
            for (var field : covered) {
                if (!primitive(field)) {
                    expected.putIfAbsent(field, null);
                }
            }
            if (!expected.isEmpty()) {
                checked.add(new Sample(sample.name(), sample.inputs(), Collections.unmodifiableMap(expected)));
            }
        }
        return new Plan(List.copyOf(checked), List.copyOf(exclusions));
    }

    private static boolean primitive(Field field) {
        return !field.steps().getLast().javaType().contains(".");
    }

    private void collect(Statement statement, String location) {
        switch (statement) {
            case Assign assign -> {
                assignments.add(new LocatedWrite(assign, location));
                collect(assign.value());
            }
            case Branch branch -> {
                collect(branch.condition());
                branch.whenTrue().forEach(child -> collect(child, location));
                branch.whenFalse().forEach(child -> collect(child, location));
            }
            default -> throw new IllegalArgumentException("Expected bound draft statements");
        }
    }

    private void collect(Value value) {
        if (value instanceof Read read) {
            var field = binding.apply(read.path());
            if (present.containsKey(field)) {
                return;
            }
            int index = present.size() + 1;
            String type = field.steps().getLast().javaType();
            String literal = switch (type) {
                case STRING -> " value" + index + " ";
                case "boolean", "java.lang.Boolean" -> {
                    flags.add(field);
                    yield "true";
                }
                case "byte", "java.lang.Byte" -> Integer.toString((index - 1) % 127 + 1);
                case "short", "java.lang.Short" -> Integer.toString((index - 1) % 32767 + 1);
                default -> Integer.toString(index);
            };
            present.put(field, literal);
            missing.put(field, primitive(field) ? literal : null);
            empty.put(field, switch (type) {
                case STRING -> "";
                case "boolean", "java.lang.Boolean" -> "false";
                default -> literal;
            });
        } else if (value instanceof Operation operation) {
            var args = operation.arguments();
            args.forEach(this::collect);
            if (operation.op() == Op.EQUAL) {
                if (args.getFirst() instanceof Read left && args.getLast() instanceof Text right) {
                    variant(Map.of(binding.apply(left.path()), right.value()));
                } else if (args.getLast() instanceof Read right && args.getFirst() instanceof Text left) {
                    variant(Map.of(binding.apply(right.path()), left.value()));
                }
            }
        } else if (value instanceof Coalesce coalesce) {
            var args = coalesce.arguments();
            args.forEach(this::collect);
            var inputs = new LinkedHashMap<Field, String>();
            for (var arg : args) {
                collectInputs(arg, inputs);
            }
            for (int i = 0; i < args.size() - 1; i++) {
                if (args.get(i) instanceof Read read) {
                    inputs.put(binding.apply(read.path()), "");
                    variant(inputs);
                }
                var prefix = new LinkedHashMap<Field, String>();
                collectInputs(args.get(i), prefix);
                prefix.keySet().forEach(field -> inputs.put(field, null));
                if (!prefix.isEmpty()) {
                    variant(inputs);
                }
            }
        }
    }

    private void collectInputs(Value value, Map<Field, String> inputs) {
        switch (value) {
            case Read read -> {
                var field = binding.apply(read.path());
                inputs.put(field, present.get(field));
            }
            case Operation op -> op.arguments().forEach(arg -> collectInputs(arg, inputs));
            case Coalesce coalesce -> coalesce.arguments().forEach(arg -> collectInputs(arg, inputs));
            default -> { }
        }
    }

    private void variant(Map<Field, String> overrides) {
        for (var existing : variants) {
            boolean compatible = overrides.entrySet().stream().allMatch(e ->
                    !existing.containsKey(e.getKey()) || Objects.equals(existing.get(e.getKey()), e.getValue()));
            if (compatible) {
                existing.putAll(overrides);
                return;
            }
        }
        if (variants.size() < MAX_VARIANTS) {
            variants.add(new LinkedHashMap<>(overrides));
        } else {
            exclusions.add("Варианты условий и COALESCE сверх лимита " + MAX_VARIANTS + " не проверены");
        }
    }

    private void sample(List<Sample> samples, List<Statement> statements, String name, Map<Field, String> inputs) {
        if (samples.stream().anyMatch(sample -> sample.inputs().equals(inputs))) {
            return;
        }
        var lastWrites = new LinkedHashMap<Field, Assign>();
        execute(statements, inputs, lastWrites);
        observable.addAll(lastWrites.values());
        var expected = new LinkedHashMap<Field, String>();
        lastWrites.forEach((field, assign) -> expected.put(field, evaluate(assign.value(), inputs)));
        samples.add(new Sample(name, Collections.unmodifiableMap(inputs), Collections.unmodifiableMap(expected)));
    }

    private void execute(List<Statement> statements, Map<Field, String> inputs, Map<Field, Assign> writes) {
        for (var statement : statements) {
            if (statement instanceof Assign assign) {
                writes.put(binding.apply(assign.target()), assign);
            } else if (statement instanceof Branch branch) {
                var body = matches(branch.condition(), inputs) ? branch.whenTrue() : branch.whenFalse();
                execute(body, inputs, writes);
            }
        }
    }

    private String evaluate(Value value, Map<Field, String> inputs) {
        return switch (value) {
            case Read read -> inputs.get(binding.apply(read.path()));
            case Text text -> text.value();
            case NullValue ignored -> null;
            case Coalesce coalesce -> coalesce.arguments().stream().map(arg -> evaluate(arg, inputs))
                    .filter(Objects::nonNull).findFirst().orElse(null);
            case Operation op -> {
                var args = op.arguments();
                if (op.op() == Op.CHOICE) {
                    yield evaluate(args.get(matches(args.getFirst(), inputs) ? 1 : 2), inputs);
                }
                var first = evaluate(args.getFirst(), inputs);
                if (first == null) {
                    yield null;
                }
                yield switch (op.op()) {
                    case CONCAT -> {
                        var second = evaluate(args.getLast(), inputs);
                        yield second == null ? null : first + second;
                    }
                    case TRIM -> first.replaceAll("^ +| +\\z", "");
                    case LENGTH -> Long.toString(first.codePoints().count());
                    case SUBSTRING -> {
                        long from = Long.parseLong(((Text) args.get(1)).value()) - 1;
                        long length = Long.parseLong(((Text) args.get(2)).value());
                        int[] points = first.codePoints().skip(Math.max(0, from))
                                .limit(Math.max(0, length + Math.min(0, from))).toArray();
                        yield new String(points, 0, points.length);
                    }
                    default -> throw new IllegalArgumentException("Expected a scalar draft expression");
                };
            }
            default -> throw new IllegalArgumentException("Expected a bound draft value");
        };
    }

    private boolean matches(Value condition, Map<Field, String> inputs) {
        var op = (Operation) condition;
        var args = op.arguments();
        return switch (op.op()) {
            case AND -> matches(args.getFirst(), inputs) && matches(args.getLast(), inputs);
            case OR -> matches(args.getFirst(), inputs) || matches(args.getLast(), inputs);
            case EQUAL -> {
                var first = evaluate(args.getFirst(), inputs);
                yield first != null && first.equals(evaluate(args.getLast(), inputs));
            }
            case IS_NULL -> evaluate(args.getFirst(), inputs) == null;
            case IS_NOT_NULL -> evaluate(args.getFirst(), inputs) != null;
            default -> throw new IllegalArgumentException("Expected a draft predicate");
        };
    }
}
