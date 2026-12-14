package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

final class EsqlExitSemantics {

    private static final Set<String> TERMINALS = Set.of("failure", "out", "out1", "out2", "out3", "out4");
    private static final Set<String> CLAUSES = Set.of("MESSAGE", "FINALIZE", "DELETE", ";");

    record Decision(String detail, boolean maySend, boolean valid) {
    }

    private EsqlExitSemantics() {
    }

    static Decision returned(List<Token> statement) {
        if (statement.size() == 2) {
            return new Decision("RETURN без значения в Main: ошибка развёртывания BIP2912.", false, false);
        }
        int first = 1;
        int last = statement.size() - 1;
        while (wrapped(statement, first, last)) {
            first++;
            last--;
        }
        if (last == first + 1) {
            return switch (upper(statement.get(first))) {
                case "TRUE" -> new Decision("Неявный выход через терминал `out`.", true, true);
                case "FALSE", "NULL", "UNKNOWN" ->
                        new Decision("Неявного выхода через терминал `out` нет.", false, true);
                default -> conditionalReturn();
            };
        }
        return conditionalReturn();
    }

    private static Decision conditionalReturn() {
        return new Decision("Неявный `out`, только если выражение вернёт TRUE. "
                + "FALSE, NULL и UNKNOWN останавливают отправку. Тип и результат выражения не проверены.",
                true, true);
    }

    static Decision propagation(List<Token> statement) {
        if (!"TO".equals(upper(statement.get(1)))) {
            return destination("out");
        }
        if (statement.size() < 5) {
            return invalidDestination();
        }
        boolean label = "LABEL".equals(upper(statement.get(2)));
        if (!label && !"TERMINAL".equals(upper(statement.get(2)))) {
            return new Decision("Не удалось распознать форму назначения PROPAGATE.", true, false);
        }
        int first = 3;
        int last = clauseStart(statement, first);
        while (wrapped(statement, first, last)) {
            first++;
            last--;
        }
        if (first == last) {
            return new Decision("Не указано выражение назначения PROPAGATE.", true, false);
        }
        String value = statement.get(first).text();
        if (last == first + 1 && value.startsWith("'")) {
            String name = value.substring(1, value.length() - 1).replace("''", "'");
            if (label) {
                return new Decision("Переход к Label: проверьте наличие метки и связи в .msgflow.", true, true);
            }
            if ("nowhere".equals(name)) {
                return nowhere();
            }
            if (TERMINALS.contains(name)) {
                return destination(name);
            }
            return invalidDestination();
        }
        if (!label && last == first + 2 && "-".equals(value)) {
            return switch (statement.get(first + 1).text()) {
                case "2" -> nowhere();
                case "1" -> destination("failure");
                default -> invalidDestination();
            };
        }
        if (last == first + 1 && value.matches("[0-9]+")) {
            if (label) {
                return invalidDestination();
            }
            return switch (value) {
                case "0" -> destination("out");
                case "1", "2", "3", "4" -> destination("out" + value);
                default -> invalidDestination();
            };
        }
        if (last == first + 1 && Set.of("NULL", "TRUE", "FALSE", "UNKNOWN")
                .contains(upper(statement.get(first)))) {
            return invalidDestination();
        }
        return new Decision(label
                ? "Динамический Label: выражение и соединения нужно проверить вручную."
                : "Динамическое назначение: допустимый терминал, отсутствие отправки или ошибка "
                        + "зависят от результата выражения.", true, true);
    }

    private static int clauseStart(List<Token> statement, int start) {
        int depth = 0;
        for (int i = start; i < statement.size(); i++) {
            var word = upper(statement.get(i));
            if (depth == 0 && CLAUSES.contains(word) && !Set.of(".", ":").contains(statement.get(i - 1).text())) {
                return i;
            }
            if ("(".equals(word) || "[".equals(word)) {
                depth++;
            } else if (")".equals(word) || "]".equals(word)) {
                depth--;
            }
        }
        return statement.size();
    }

    private static boolean wrapped(List<Token> statement, int first, int last) {
        if (last - first < 3 || !"(".equals(statement.get(first).text()) || !")".equals(statement.get(last - 1).text())) {
            return false;
        }
        int depth = 0;
        for (int i = first; i < last - 1; i++) {
            if ("(".equals(statement.get(i).text())) {
                depth++;
            } else if (")".equals(statement.get(i).text()) && --depth == 0) {
                return false;
            }
        }
        return depth == 1;
    }

    private static Decision destination(String terminal) {
        return new Decision("Явный выход через терминал `" + terminal + "`.", true, true);
    }

    private static Decision nowhere() {
        return new Decision("Сообщение не отправляется. Это не RETURN, выполнение продолжается.", false, true);
    }

    private static Decision invalidDestination() {
        return new Decision("Статическое назначение PROPAGATE вне документированного набора, "
                + "проверьте обработку исключения.", false, false);
    }

    private static String upper(Token token) {
        return token.text().toUpperCase(Locale.ROOT);
    }
}
