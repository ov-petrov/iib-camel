package ru.petrovov.iib_camel.converter.cli;

import java.util.List;
import java.util.regex.Pattern;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;

final class EsqlFlowReport {

    private static final Pattern BACKTICKS = Pattern.compile("`+");
    private static final Pattern RETURN_TRUE = Pattern.compile("(?is)^RETURN\\s+TRUE\\s*;$");
    private static final Pattern RETURN_FALSE = Pattern.compile("(?is)^RETURN\\s+FALSE\\s*;$");

    private EsqlFlowReport() {
    }

    static String render(List<Event> events, String failure) {
        var report = new StringBuilder("""
                # Перенос ESQL-потока

                Отчёт не генерирует маршруты и не подтверждает эквивалентность IIB/ACE.
                Позиции указаны как строка:столбец исходного ESQL; условия записаны в порядке вложенности.
                Вызовы могут менять состояние. Проверьте их побочные эффекты, исходы PROPAGATE,
                повторную сборку сообщения, Compute Mode и соединения терминалов по msgflow.
                Входы, отведённые на другой терминал или завершённые ранним RETURN,
                маршрутизирует вызывающий код, а не сгенерированный маппер.

                ## XML-маппинг

                """);
        if (failure == null) {
            report.append("DTO и MapStruct-маппер сгенерированы для выделенной XML-части. ")
                    .append("Прочие операции оставлены для ручного переноса.\n\n");
        } else {
            report.append("Маппер не сгенерирован.\n\n");
            block(report, failure);
        }
        report.append("## Выходы и условия\n\n");
        var exits = events.stream().filter(EsqlFlowReport::isExit).toList();
        if (exits.isEmpty()) {
            report.append("Выходы не распознаны.\n\n");
        } else {
            exits.forEach(event -> entry(report, event));
        }
        report.append("## Остальные операции исходного ESQL\n\n");
        events.stream().filter(event -> !isExit(event)).forEach(event -> entry(report, event));
        return report.toString();
    }

    private static boolean isExit(Event event) {
        return "EXIT".equals(event.kind()) || "RETURN".equals(event.kind());
    }

    private static void entry(StringBuilder report, Event event) {
        report.append("### ").append(event.kind()).append(" · ").append(event.line()).append(':')
                .append(event.column()).append("\n\n");
        var statement = event.statement().strip();
        if ("RETURN".equals(event.kind())) {
            if (RETURN_TRUE.matcher(statement).matches()) {
                report.append("Неявный выход через терминал `out`.\n\n");
            } else if (RETURN_FALSE.matcher(statement).matches()) {
                report.append("Неявного выхода через терминал `out` нет.\n\n");
            }
        }
        if (event.conditions().isEmpty()) {
            report.append("Без условия.\n\n");
        } else {
            report.append("Условие:\n\n");
            block(report, String.join("\nAND ", event.conditions()));
        }
        block(report, statement);
    }

    private static void block(StringBuilder report, String value) {
        var matcher = BACKTICKS.matcher(value);
        int length = 3;
        while (matcher.find()) {
            length = Math.max(length, matcher.group().length() + 1);
        }
        var fence = "`".repeat(length);
        report.append(fence).append('\n').append(value).append('\n').append(fence).append("\n\n");
    }
}
