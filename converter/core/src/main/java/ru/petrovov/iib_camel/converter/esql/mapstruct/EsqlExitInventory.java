package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

final class EsqlExitInventory {

    private static final Set<String> CANDIDATES = Set.of("PROPAGATE", "RETURN", "THROW", "RESIGNAL",
            "LEAVE", "ITERATE", "EVAL");
    private static final Set<String> FIELD_SYNTAX = Set.of(".", ":");

    private EsqlExitInventory() {
    }

    static List<Event> scan(String source, List<Token> tokens, int from, int to, boolean inRoutine) {
        var events = new ArrayList<Event>();
        for (int i = from; i < to; i++) {
            var token = tokens.get(i);
            String word = upper(token);
            if (i > from && FIELD_SYNTAX.contains(tokens.get(i - 1).text())) {
                continue;
            }
            boolean handler = "DECLARE".equals(word) && i + 2 < to
                    && Set.of("EXIT", "CONTINUE").contains(upper(tokens.get(i + 1)))
                    && "HANDLER".equals(upper(tokens.get(i + 2)));
            if (!handler && !CANDIDATES.contains(word)) {
                continue;
            }
            int end = i + 1;
            while (end < to && !";".equals(tokens.get(end).text())) {
                if (handler && (CANDIDATES.contains(upper(tokens.get(end))) || "BEGIN".equals(upper(tokens.get(end))))) {
                    break;
                }
                end++;
            }
            if (end < to && ";".equals(tokens.get(end).text())) {
                end++;
            }
            String snippet = source.substring(token.start(), tokens.get(end - 1).end());
            String kind = inRoutine ? "ROUTINE_CANDIDATE" : "CANDIDATE";
            events.add(new Event(kind, token.line(), token.column(), snippet, List.of(),
                    description(handler ? "HANDLER" : word, inRoutine)));
        }
        return events;
    }

    private static String description(String word, boolean inRoutine) {
        return switch (word) {
            case "RETURN" -> inRoutine
                    ? "Возврат вызывающему ESQL, не терминал узла. Достижимость не проверена."
                    : "Возврат: определите, относится ли он к Main или к вложенной подпрограмме.";
            case "HANDLER" -> "Обработчик SQLSTATE. EXIT покидает область обработчика, CONTINUE "
                    + "продолжает после операции. Проверьте вложенность и фактическую ветку.";
            case "THROW", "RESIGNAL" -> "Возможная передача исключения обработчику или за пределы узла. "
                    + "Это не доказанный выход на Failure.";
            case "LEAVE", "ITERATE" -> "Переход внутри цикла или блока, не терминал узла.";
            case "EVAL" -> "Динамический ESQL: его операции и выходы нельзя определить только из этого текста.";
            default -> "Возможная отправка через PROPAGATE; достижимость и назначение требуют проверки.";
        };
    }

    private static String upper(Token token) {
        return token.text().toUpperCase(Locale.ROOT);
    }
}
