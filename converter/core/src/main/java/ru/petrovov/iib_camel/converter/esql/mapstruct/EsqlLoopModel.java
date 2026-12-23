package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentPath;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;

import java.util.List;

public final class EsqlLoopModel {

    private EsqlLoopModel() {
    }

    public enum Root {
        INPUT,
        OUTPUT,
        ALIAS
    }

    public record Program(String moduleName, List<Statement> statements, EsqlMapping.Program prefix) {
        public Program(String moduleName, List<Statement> statements) {
            this(moduleName, statements, null);
        }

        public Program {
            statements = List.copyOf(statements);
        }
    }

    public record Ref(Position position, Root root, String symbol, List<Step> steps) {
        public Ref {
            steps = List.copyOf(steps);
        }
    }

    public record Step(Segment segment, Index index) {
    }

    public sealed interface Index permits Selection, At {
    }

    public enum Selection implements Index {
        ALL,
        LAST
    }

    public record At(Value index) implements Index {
    }

    public sealed interface Statement permits ForEach, Repeat, Branch, Assign, DeclareInt, AssignInt, Bind, Append,
            EnvironmentBind, EnvironmentCreate, EnvironmentAssign, DeclareCharacter, AssignCharacter {
        Position position();
    }

    public record ForEach(Position position, String item, Ref collection, List<Statement> body) implements Statement {
        public ForEach {
            body = List.copyOf(body);
        }
    }

    public record Repeat(Position position, List<Statement> body, Condition until) implements Statement {
        public Repeat {
            body = List.copyOf(body);
        }
    }

    public record Branch(Position position, Condition condition, List<Statement> whenTrue, List<Statement> whenFalse)
            implements Statement {
        public Branch {
            whenTrue = List.copyOf(whenTrue);
            whenFalse = List.copyOf(whenFalse);
        }
    }

    public record Assign(Position position, Ref target, Value value, boolean valueOnly) implements Statement {
    }

    public record DeclareInt(Position position, String symbol, Value initial) implements Statement {
    }

    public record AssignInt(Position position, String symbol, Value value) implements Statement {
    }

    public record DeclareCharacter(Position position, String symbol, Value initial) implements Statement {
    }

    public record AssignCharacter(Position position, String symbol, Value value) implements Statement {
    }

    public record Bind(Position position, String symbol, Ref target) implements Statement {
    }

    public record EnvironmentBind(Position position, String alias, EnvironmentPath path) implements Statement {
    }

    public record EnvironmentCreate(Position position, EnvironmentPath path, String alias) implements Statement {
    }

    public record EnvironmentAssign(Position position, EnvironmentPath path, Value value) implements Statement {
    }

    public record Append(Position position, Ref parent, Segment child, String alias) implements Statement {
    }

    public record Condition(Position position, Value left, String operator, Value right) {
    }

    public sealed interface Value permits Text, IntegerValue, Read, Variable, Cardinality, Arithmetic, NullValue,
        EnvironmentRead, Coalesce, CharacterVariable, RowRead, Trim, Substring {
    }

    public record Text(String value) implements Value {
    }

    public record IntegerValue(long value) implements Value {
    }

    public record Read(Ref path) implements Value {
    }

    public record EnvironmentRead(EnvironmentPath path) implements Value {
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

    public record Trim(Value source) implements Value {
    }

    public record Substring(Value source, int start, int length) implements Value {
    }

    public record Variable(String symbol) implements Value {
    }

    public record CharacterVariable(String symbol) implements Value {
    }

    public record RowRead(String symbol, String column) implements Value {
    }

    public record Cardinality(Ref collection) implements Value {
    }

    public record Arithmetic(Value left, String operator, Value right) implements Value {
    }

    public record NullValue() implements Value {
    }
}
