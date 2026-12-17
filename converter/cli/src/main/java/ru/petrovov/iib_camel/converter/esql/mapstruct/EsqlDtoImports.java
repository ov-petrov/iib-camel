package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class EsqlDtoImports {

    private static final Set<String> RESERVED = Set.of(
            "BeanMapping", "Mapper", "Mapping", "MappingTarget", "Named", "WorkEnvironment");

    private final String mapperPackage;
    private final List<String> dtoPackages = new ArrayList<>();
    private final Set<String> reserved = new HashSet<>(RESERVED);
    private final Map<String, String> imported = new HashMap<>();

    EsqlDtoImports(String mapperPackage, String mapperName, String input, String output) {
        this.mapperPackage = mapperPackage;
        reserved.add(mapperName);
        reserved.add(mapperName + "Values");
        reserved.add(mapperName + "ScalarValue");
        for (String root : List.of(input, output)) {
            int boundary = root.lastIndexOf('.');
            if (boundary > 0) {
                String dtoPackage = root.substring(0, boundary + 1);
                if (!dtoPackages.contains(dtoPackage)) {
                    dtoPackages.add(dtoPackage);
                }
            }
        }
        dtoPackages.sort((left, right) -> Integer.compare(right.length(), left.length()));
        reference(input);
        reference(output);
    }

    String reference(String qualified) {
        for (String dtoPackage : dtoPackages) {
            if (!qualified.startsWith(dtoPackage)) {
                continue;
            }
            String local = qualified.substring(dtoPackage.length());
            int nested = local.indexOf('.');
            String top = nested < 0 ? local : local.substring(0, nested);
            if (reserved.contains(top)) {
                return qualified;
            }
            String outer = dtoPackage + top;
            String previous = imported.putIfAbsent(top, outer);
            return previous == null || previous.equals(outer) ? local : qualified;
        }
        return qualified;
    }

    void appendTo(StringBuilder header) {
        imported.values().stream().sorted()
                .filter(name -> !name.substring(0, name.lastIndexOf('.')).equals(mapperPackage))
                .forEach(name -> header.append("import ").append(name).append(";\n"));
    }
}
