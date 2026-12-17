package ru.petrovov.iib_camel.converter.esql.mapstruct;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Field;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Step;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class EsqlOutputTree {

    private final Map<String, EsqlOutputTree> children = new LinkedHashMap<>();
    private final Step step;
    private final String suffix;
    private String presence;

    EsqlOutputTree() {
        this(null, "");
    }

    private EsqlOutputTree(Step step, String suffix) {
        this.step = step;
        this.suffix = suffix;
    }

    List<EsqlOutputTree> add(Field field) {
        var path = new ArrayList<EsqlOutputTree>();
        var parent = this;
        for (int i = 0; i < field.steps().size(); i++) {
            var member = field.steps().get(i);
            String name = EsqlFieldMappings.property(member.setter());
            var child = parent.children.get(name);
            if (child == null) {
                child = new EsqlOutputTree(member, parent.suffix + member.setter().substring(3));
                parent.children.put(name, child);
            } else if (child.children.isEmpty() || i == field.steps().size() - 1) {
                throw new IllegalArgumentException("Duplicate output Java member: " + name);
            } else if (!child.step.equals(member)) {
                throw new IllegalArgumentException("Conflicting output Java container: " + name);
            }
            path.add(child);
            parent = child;
        }
        path.removeLast();
        return path;
    }

    String presenceFlag(Map<EsqlOutputTree, String> flags) {
        if (presence == null) {
            presence = "has" + suffix;
            for (int i = 2; flags.containsValue(presence); i++) {
                presence = "has" + suffix + i;
            }
            flags.put(this, presence);
        }
        return presence;
    }

    String cleanup() {
        return cleanup("target", "        ", null, "", null);
    }

    void update(StringBuilder out, String indent, String method) {
        var before = new StringBuilder();
        var cleanup = cleanup("target", indent, before, method, "target");
        out.append(before).append(indent).append(method).append("(input, target);\n").append(cleanup);
    }

    private String cleanup(String parent, String indent, StringBuilder before, String prefix, String existing) {
        var code = new StringBuilder();
        for (var child : children.values()) {
            if (child.children.isEmpty()) {
                continue;
            }
            String node = "node" + child.suffix + prefix;
            String previous = "previous" + child.suffix + prefix;
            var childBefore = before == null ? null : new StringBuilder();
            String nested = child.cleanup(node, indent + "    ", childBefore, prefix, previous);
            boolean optional = !child.step.required()
                && child.children.values().stream().noneMatch(item -> !item.step.javaType().contains("."));
            if (!optional && nested.isEmpty()) {
                continue;
            }
            if (before != null) {
                before.append("        var ").append(previous).append(" = ");
                if (!existing.equals("target")) {
                    before.append(existing).append(" == null ? null : ");
                }
                before.append(existing).append('.').append(child.step.getter()).append("();\n").append(childBefore);
            }
            code.append(indent).append("var ").append(node).append(" = ").append(parent)
                .append('.').append(child.step.getter()).append("();\n");
            if (!nested.isEmpty()) {
                code.append(indent).append("if (").append(node).append(" != null) {\n").append(nested);
            }
            if (optional) {
                var empty = new ArrayList<String>();
                if (before != null) {
                    empty.add(previous + " == null");
                }
                if (child.presence != null) {
                    empty.add("!computed." + child.presence);
                }
                child.children.values().forEach(item -> empty.add(node + "." + item.step.getter() + "() == null"));
                String padding = nested.isEmpty() ? indent : indent + "    ";
                if (nested.isEmpty()) {
                    empty.addFirst(node + " != null");
                }
                code.append(padding).append("if (").append(String.join(" && ", empty)).append(") {\n")
                    .append(padding).append("    ").append(parent).append('.').append(child.step.setter())
                    .append("(null);\n").append(padding).append("}\n");
            }
            if (!nested.isEmpty()) {
                code.append(indent).append("}\n");
            }
        }
        return code.toString();
    }
}
