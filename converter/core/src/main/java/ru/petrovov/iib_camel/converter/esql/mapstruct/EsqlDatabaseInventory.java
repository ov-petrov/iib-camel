package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowTokens.Token;

final class EsqlDatabaseInventory {

    private static final Set<String> FIELD_SYNTAX = Set.of(".", ":");

    private EsqlDatabaseInventory() {
    }

    static List<Event> scan(String source, List<Token> tokens) {
        var result = new ArrayList<Event>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (i > 0 && FIELD_SYNTAX.contains(tokens.get(i - 1).text())) {
                continue;
            }
            if (at(tokens, i, "PASSTHRU")) {
                result.add(event("DB_MANUAL", token, source, tokens, i, i,
                        "Проверьте SQL из PASSTHRU вручную. Для распознанной процедуры с результатом ROW "
                        + "см. раздел «Интерфейс справочников»."));
            } else if (at(tokens, i, "DATABASE") && ".".equals(tokens.get(i + 1).text())) {
                int start = i;
                boolean write = false;
                if (at(tokens, i - 2, "INSERT") && at(tokens, i - 1, "INTO")
                        || at(tokens, i - 2, "DELETE") && at(tokens, i - 1, "FROM")) {
                    start = i - 2;
                    write = true;
                } else if (at(tokens, i - 1, "UPDATE")) {
                    start = i - 1;
                    write = true;
                } else {
                    for (int p = i - 1; p >= 0 && !";".equals(tokens.get(p).text()); p--) {
                        if (at(tokens, p, "SELECT")) {
                            start = p;
                            break;
                        }
                    }
                }
                var detail = write ? "Запись в БД вне профиля: Java не генерируется."
                        : "Ссылка на БД в исходнике. Автоматически перенесены только методы "
                        + "из раздела «Интерфейс справочников». Для остальных выборок "
                        + "назначение в итоговом XML не подтверждено; проверьте исходные присваивания.";
                if (!write && start < i) {
                    var recipient = directRecipient(source, tokens, start);
                    if (recipient != null) {
                        detail += " Непосредственный получатель по исходному SET: " + recipient
                                + ". Это не доказанная связь с итоговым XML.";
                    }
                }
                result.add(event(write ? "DB_WRITE" : "DB_REFERENCE", token, source, tokens, start, i, detail));
            }
        }
        return result;
    }

    private static String directRecipient(String source, List<Token> tokens, int select) {
        int equals = select - 1;
        while (at(tokens, equals, "(")) {
            equals--;
        }
        if (!at(tokens, equals, "=")) {
            return null;
        }
        for (int i = equals - 1; i >= 0 && !at(tokens, i, ";"); i--) {
            if (at(tokens, i, "SET") && (i == 0 || !FIELD_SYNTAX.contains(tokens.get(i - 1).text()))) {
                return source.substring(tokens.get(i).end(), tokens.get(equals).start()).strip();
            }
            if (at(tokens, i, "DECLARE") || at(tokens, i, "IF") || at(tokens, i, "WHERE")) {
                break;
            }
        }
        return null;
    }

    private static Event event(String kind, Token location, String source, List<Token> tokens,
                               int start, int position, String detail) {
        int end = position;
        while (end + 1 < tokens.size() && !";".equals(tokens.get(end).text())) {
            end++;
        }
        return new Event(kind, location.line(), location.column(),
                source.substring(tokens.get(start).start(), tokens.get(end).end()), List.of(), detail);
    }

    private static boolean at(List<Token> tokens, int index, String word) {
        return index >= 0 && index < tokens.size() && word.equalsIgnoreCase(tokens.get(index).text());
    }
}
