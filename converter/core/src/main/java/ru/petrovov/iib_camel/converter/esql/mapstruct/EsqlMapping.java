package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;

public final class EsqlMapping {

    private EsqlMapping() {
    }

    public enum Root {
        INPUT,
        OUTPUT
    }

    public record Position(int line, int column) {
    }

    public record Segment(String namespace, String name) {
    }

    public record Path(Root root, List<Segment> segments) {
        public Path {
            segments = List.copyOf(segments);
        }
    }

    public record Program(String moduleName, List<Statement> statements) {
        public Program {
            statements = List.copyOf(statements);
        }
    }

    public sealed interface Statement permits Assign, Branch, EnvironmentBind, EnvironmentCreate, EnvironmentAssign,
        DeclareString, AssignString, AssignRow {
        Position position();
    }

    public record Assign(Position position, Path target, Value value, boolean valueOnly) implements Statement {
        public Assign(Position position, Path target, Value value) {
            this(position, target, value, false);
        }
    }

    public record AssignRow(Position position, String symbol, Lookup lookup) implements Statement {
    }

    public record DeclareString(Position position, String symbol, Value initial) implements Statement {
    }

    public record AssignString(Position position, String symbol, Value value) implements Statement {
    }

    public record EnvironmentPath(String alias, List<String> segments) {
        public EnvironmentPath {
            segments = List.copyOf(segments);
        }
    }

    public record EnvironmentBind(Position position, String alias, EnvironmentPath path) implements Statement {
    }

    public record EnvironmentCreate(Position position, EnvironmentPath path, String alias) implements Statement {
    }

    public record EnvironmentAssign(Position position, EnvironmentPath path, Value value) implements Statement {
    }

    public record Branch(Position position, Operation condition,
                         List<Statement> whenTrue, List<Statement> whenFalse) implements Statement {
        public Branch(Position position, Value left, Value right, List<Statement> whenTrue, List<Statement> whenFalse) {
            this(position, new Operation(Op.EQUAL, left, right), whenTrue, whenFalse);
        }

        public Branch {
            whenTrue = List.copyOf(whenTrue);
            whenFalse = List.copyOf(whenFalse);
        }
    }

    public sealed interface Value permits Text, Read, EnvironmentRead, Coalesce, Lookup, NullValue, Variable,
        Operation, RowRead {
    }

    public enum Op {
        TRIM, SUBSTRING, LENGTH, CONCAT, CHOICE, EXISTS, EQUAL, AND, OR, IS_NULL, IS_NOT_NULL
    }

    public record Operation(Op op, List<Value> arguments) implements Value {
        public Operation(Op op, Value... arguments) {
            this(op, List.of(arguments));
        }

        public Operation {
            arguments = List.copyOf(arguments);
        }
    }

    public record RowRead(String symbol, String column) implements Value {
    }

    public record Text(String value) implements Value {
    }

    public record Read(Path path) implements Value {
    }

    public record Variable(String symbol) implements Value {
    }

    public record NullValue() implements Value {
    }

    public record EnvironmentRead(EnvironmentPath path) implements Value {
        public EnvironmentRead(String key) {
            this(new EnvironmentPath(null, List.of(key.split("\\."))));
        }

        public String key() {
            return String.join(".", path.segments());
        }
    }

    public record Coalesce(List<Value> arguments) implements Value {
        public Coalesce {
            arguments = List.copyOf(arguments);
            if (arguments.size() < 2) {
                throw new IllegalArgumentException("COALESCE requires at least two arguments");
            }
        }

        public Coalesce(Value primary, Text fallback) {
            this(List.of(primary, fallback));
        }
    }

    public enum LookupPredicate {
        EQUAL, COMMA_DELIMITED_CONTAINS
    }

    public record LookupKey(String column, Value value, LookupPredicate predicate) {
        public LookupKey(String column, Value value) {
            this(column, value, LookupPredicate.EQUAL);
        }
    }

    public enum LookupKind {
        SCALAR, ROW, PROCEDURE, EXISTS
    }

    public record Lookup(Position position, List<String> table, String resultColumn, List<LookupKey> keys,
                         LookupKind kind) implements Value {
        public Lookup(Position position, List<String> table, String resultColumn, List<LookupKey> keys) {
            this(position, table, resultColumn, keys, LookupKind.SCALAR);
        }

        public boolean row() {
            return kind == LookupKind.ROW || kind == LookupKind.PROCEDURE;
        }

        public Lookup {
            table = List.copyOf(table);
            keys = List.copyOf(keys);
        }
    }
}
