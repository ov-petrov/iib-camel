package ru.petrovov.iib_camel.converter.esql.mapstruct;

public final class EsqlMapStructCompiler {

    private EsqlMapStructCompiler() {
    }

    public static String compile(String source, EsqlMapStructBindings bindings) {
        return EsqlMapStructGenerator.generate(EsqlMapStructParser.parse(source), bindings);
    }
}
