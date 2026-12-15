package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.AssignString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Coalesce;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.DeclareString;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentAssign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentBind;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.EnvironmentCreate;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Lookup;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Statement;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Value;

public record EsqlLookupPlan(String repositoryType, List<Hook> hooks) {

    public enum UseKind {
        XML_VALUE, XML_CHOICE, IF, LOOKUP_KEY, UNKNOWN
    }

    public record Use(UseKind kind, String detail, Position position) {
    }

    public record Hook(String method, Lookup lookup, List<Use> uses) {
        public Hook {
            uses = List.copyOf(uses);
        }

        Hook(String method, Lookup lookup) {
            this(method, lookup, List.of());
        }
    }

    public EsqlLookupPlan {
        hooks = List.copyOf(hooks);
    }

    static EsqlLookupPlan build(Program program, String packageName, String mapperName) {
        var hooks = new ArrayList<Hook>();
        collect(program.statements(), hooks);
        if (hooks.isEmpty()) {
            return new EsqlLookupPlan(packageName + "." + mapperName + "LookupRepository", List.of());
        }
        var trace = EsqlLookupTrace.analyze(program.statements());
        var traced = hooks.stream().map(hook -> new Hook(hook.method(), hook.lookup(),
                trace.getOrDefault(hook.lookup(), List.of()))).toList();
        return new EsqlLookupPlan(packageName + "." + mapperName + "LookupRepository", traced);
    }

    String simpleName() {
        return repositoryType.substring(repositoryType.lastIndexOf('.') + 1);
    }

    String repositorySource() {
        String packageName = repositoryType.substring(0, repositoryType.lastIndexOf('.'));
        var source = new StringBuilder("package ").append(packageName).append(";\n\n");
        source.append("public interface ").append(simpleName()).append(" {\n");
        for (var hook : hooks) {
            source.append("    java.lang.String ").append(hook.method()).append('(');
            for (int i = 0; i < hook.lookup().keys().size(); i++) {
                if (i > 0) {
                    source.append(", ");
                }
                source.append("java.lang.String key").append(i + 1);
            }
            source.append(");\n");
        }
        return source.append("}\n").toString();
    }

    private static void collect(List<Statement> statements, List<Hook> hooks) {
        for (var statement : statements) {
            switch (statement) {
                case Assign assign -> collect(assign.value(), hooks);
                case DeclareString declaration -> collect(declaration.initial(), hooks);
                case AssignString assign -> collect(assign.value(), hooks);
                case EnvironmentAssign assign -> collect(assign.value(), hooks);
                case EnvironmentBind bind -> {
                }
                case EnvironmentCreate create -> {
                }
                case Branch branch -> {
                    collect(branch.left(), hooks);
                    collect(branch.right(), hooks);
                    collect(branch.whenTrue(), hooks);
                    collect(branch.whenFalse(), hooks);
                }
            }
        }
    }

    private static void collect(Value value, List<Hook> hooks) {
        if (value instanceof Lookup lookup) {
            hooks.add(new Hook("lookup" + (hooks.size() + 1), lookup));
        } else if (value instanceof Coalesce coalesce) {
            collect(coalesce.primary(), hooks);
        }
    }
}
