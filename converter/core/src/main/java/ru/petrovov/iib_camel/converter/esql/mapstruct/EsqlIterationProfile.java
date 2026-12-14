package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

public final class EsqlIterationProfile {

    private static final Set<String> STATEMENT_BOUNDARIES = Set.of(";", "BEGIN", "THEN", "ELSE", "DO", "REPEAT");

    private EsqlIterationProfile() {
    }

    public static boolean applies(String source) {
        try {
            var tokens = new EsqlFlowTokens(source).scan();
            for (int i = 0; i + 1 < tokens.size(); i++) {
                if (matches(tokens, i, "CARDINALITY") && matches(tokens, i + 1, "(")
                        && !matches(tokens, i - 1, ".") && !matches(tokens, i - 1, ":")) {
                    return true;
                }
                boolean forLoop = matches(tokens, i, "FOR") && matches(tokens, i + 2, "AS");
                boolean append = matches(tokens, i, "CREATE") && matches(tokens, i + 1, "LASTCHILD")
                        && matches(tokens, i + 2, "OF");
                if ((forLoop || append || matches(tokens, i, "REPEAT")) && startsStatement(tokens, i)) {
                    return true;
                }
            }
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        return false;
    }

    private static boolean startsStatement(List<Token> tokens, int index) {
        if (matches(tokens, index - 1, ":") && index >= 2) {
            index -= 2;
        }
        return index == 0 || STATEMENT_BOUNDARIES.contains(tokens.get(index - 1).text().toUpperCase(Locale.ROOT));
    }

    private static boolean matches(List<Token> tokens, int index, String expected) {
        return index >= 0 && index < tokens.size() && expected.equalsIgnoreCase(tokens.get(index).text());
    }
}
