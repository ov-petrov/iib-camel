package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;

final class EsqlEnvironmentJava {

    private EsqlEnvironmentJava() {
    }

    static String arguments(String alias, List<String> path) {
        var arguments = new ArrayList<String>(path.size() + 1);
        arguments.add(stringLiteral(alias));
        path.stream().map(EsqlEnvironmentJava::stringLiteral).forEach(arguments::add);
        return String.join(", ", arguments);
    }

    static String stringLiteral(String value) {
        if (value == null) {
            return "null";
        }
        var code = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '\\' -> code.append("\\\\");
                case '"' -> code.append("\\\"");
                case '\n' -> code.append("\\n");
                case '\r' -> code.append("\\r");
                case '\t' -> code.append("\\t");
                default -> {
                    if (c < 32 || c == 127) {
                        code.append("\\%03o".formatted((int) c));
                    } else {
                        code.append(c);
                    }
                }
            }
        }
        return code.append('"').toString();
    }

    static void appendTo(StringBuilder out) {
        out.append("""

                    static final class WorkEnvironment {
                        private final Node root = new Node(null, null);
                        private final java.util.Map<java.lang.String, Node> references = new java.util.HashMap<>();

                        private WorkEnvironment(java.util.Map<java.lang.String, java.lang.String> seed) {
                            if (seed != null) {
                                seed.forEach((key, value) -> {
                                    if (key == null || key.isEmpty()) {
                                        throw new java.lang.IllegalArgumentException("Invalid Environment seed key");
                                    }
                                    var path = key.split("\\\\.", -1);
                                    for (var segment : path) {
                                        if (segment.isEmpty()) {
                                            throw new java.lang.IllegalArgumentException("Invalid Environment seed key: " + key);
                                        }
                                    }
                                    if (value != null) {
                                        write(value, null, path);
                                    }
                                });
                            }
                        }

                        private java.lang.String read(java.lang.String slot, java.lang.String... path) {
                            var node = walk(base(slot), path, false);
                            if (node == null) {
                                return null;
                            }
                            if (!node.children.isEmpty()) {
                                throw new java.lang.IllegalStateException("Environment subtree cannot be read as a scalar: "
                                        + java.lang.String.join(".", path));
                            }
                            return node.value;
                        }

                        private void write(java.lang.String value, java.lang.String slot, java.lang.String... path) {
                            var node = walk(base(slot), path, value != null);
                            if (node == null) {
                                return;
                            }
                            if (node.parent == null) {
                                throw new java.lang.IllegalStateException("Cannot replace the Environment root");
                            }
                            if (value == null) {
                                node.parent.children.remove(node.name);
                            } else {
                                node.value = value;
                            }
                        }

                        private void create(java.lang.String bindSlot, java.lang.String sourceSlot, java.lang.String... path) {
                            var node = walk(base(sourceSlot), path, true);
                            if (bindSlot != null) {
                                references.put(bindSlot, node);
                            }
                        }

                        private void bind(java.lang.String bindSlot, java.lang.String sourceSlot, java.lang.String... path) {
                            var node = walk(base(sourceSlot), path, false);
                            references.put(bindSlot, node);
                        }

                        private Node base(java.lang.String slot) {
                            if (slot == null) {
                                return root;
                            }
                            var node = references.get(slot);
                            if (node == null) {
                                throw new java.lang.IllegalStateException("Unbound Environment reference: " + slot);
                            }
                            for (var current = node; current.parent != null; current = current.parent) {
                                if (current.parent.children.get(current.name) != current) {
                                    throw new java.lang.IllegalStateException("Environment reference points to a deleted field: " + slot);
                                }
                            }
                            return node;
                        }

                        private static Node walk(Node node, java.lang.String[] path, boolean create) {
                            for (var name : path) {
                                var child = node.children.get(name);
                                if (child == null) {
                                    if (!create) {
                                        return null;
                                    }
                                    child = new Node(node, name);
                                    node.children.put(name, child);
                                }
                                node = child;
                            }
                            return node;
                        }

                        private static final class Node {
                            private final Node parent;
                            private final java.lang.String name;
                            private final java.util.Map<java.lang.String, Node> children = new java.util.HashMap<>();
                            private java.lang.String value;

                            private Node(Node parent, java.lang.String name) {
                                this.parent = parent;
                                this.name = name;
                            }
                        }
                    }
                """);
    }
}
