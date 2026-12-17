package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntPredicate;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

final class EsqlStructureInventory {

    private static final Set<String> BOUNDARIES = Set.of("BEGIN", "DO", "THEN", "ELSE", "LOOP", "REPEAT");
    private static final Set<String> DEFINITIONS = Set.of("COMPUTE", "FUNCTION", "PROCEDURE");
    private static final Set<String> ROUTING = Set.of("PROPAGATE", "RETURN", "THROW", "RESIGNAL", "EVAL",
            "LEAVE", "ITERATE", "CALL", "BEGIN", "END", "ELSE", "WHEN");
    private static final Set<String> DATABASE = Set.of("INSERT", "UPDATE", "PASSTHRU");

    private EsqlStructureInventory() {
    }

    static List<Event> scan(String source, List<Token> tokens, IntPredicate headerOperation) {
        var events = new ArrayList<Event>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!statementStart(tokens, i)) {
                continue;
            }
            if (":".equals(word(tokens, i + 1))) {
                i += 2;
                if (i + 1 >= tokens.size()) {
                    break;
                }
            }
            var op = word(tokens, i);
            var next = word(tokens, i + 1);
            if (ROUTING.contains(op) || DATABASE.contains(op) || "BROKER".equals(op)
                    || "CREATE".equals(op) && DEFINITIONS.contains(next)
                    || "DECLARE".equals(op) && ("EXIT".equals(next) || "CONTINUE".equals(next))
                    || "DELETE".equals(op) && "FROM".equals(next)
                    || headerOperation.test(i)) {
                continue;
            }
            int end = extent(tokens, i, op);
            String detail = switch (op) {
                case "FOR", "WHILE", "LOOP", "REPEAT" ->
                        "Цикл: проверьте границы обхода и операции, которые нужно повторить для каждого элемента.";
                case "UNTIL" -> "Условие завершения: проверьте его после выполнения тела REPEAT.";
                case "IF", "ELSEIF" -> hasCardinality(tokens, i, end)
                        ? "Условие с CARDINALITY: проверьте выбор ветви для пустой и непустой коллекции." : null;
                case "CASE" -> "Ветвление: проверьте условия и порядок ветвей перед переносом присваиваний.";
                case "CREATE" -> "Создание узла: проверьте родителя, имя и позицию нового элемента в дереве.";
                case "DELETE", "ATTACH", "DETACH" -> "Изменение дерева: проверьте, какие элементы останутся в XML.";
                case "MOVE" -> "Перемещение ссылки: проверьте, на какой элемент указывают последующие обращения.";
                case "SET", "DECLARE" -> tokens.subList(i, end).stream().anyMatch(t -> "[".equals(t.text()))
                        ? "Обращение по индексу: проверьте, какой экземпляр повторяющегося элемента выбран." : null;
                default -> "Проверьте назначение оператора и его влияние на XML-маппинг.";
            };
            if (detail != null) {
                Token start = tokens.get(i);
                String snippet = source.substring(start.start(), tokens.get(end - 1).end());
                events.add(new Event("STRUCTURE_CANDIDATE", start.line(), start.column(), snippet, List.of(), detail));
            }
            i = end - 1;
        }
        return events;
    }

    private static boolean statementStart(List<Token> tokens, int i) {
        if (i == 0 || ";".equals(tokens.get(i - 1).text())) {
            return true;
        }
        if (!BOUNDARIES.contains(word(tokens, i - 1))) {
            return false;
        }
        return i < 2 || switch (word(tokens, i - 2)) {
            case "END", "." -> false;
            default -> true;
        };
    }

    private static int extent(List<Token> tokens, int start, String op) {
        var delimiter = switch (op) {
            case "FOR", "WHILE" -> "DO";
            case "IF", "ELSEIF", "CASE" -> "THEN";
            case "LOOP", "REPEAT" -> op;
            default -> ";";
        };
        int end = start;
        while (end + 1 < tokens.size()) {
            String current = word(tokens, end++);
            if (";".equals(current) || delimiter.equals(current)) {
                break;
            }
        }
        return end;
    }

    private static boolean hasCardinality(List<Token> tokens, int start, int end) {
        for (int i = start + 1; i + 1 < end; i++) {
            if ("CARDINALITY".equals(word(tokens, i)) && "(".equals(tokens.get(i + 1).text())) {
                return true;
            }
        }
        return false;
    }

    private static String word(List<Token> tokens, int i) {
        return tokens.get(i).text().toUpperCase(Locale.ROOT);
    }
}
