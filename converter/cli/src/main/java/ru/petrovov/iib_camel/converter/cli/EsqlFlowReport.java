package ru.petrovov.iib_camel.converter.cli;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlLookupPlan;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.*;

import java.util.List;
import java.util.regex.Pattern;

final class EsqlFlowReport {

    private static final Pattern BACKTICKS = Pattern.compile("`+");

    private EsqlFlowReport() {
    }

    static String render(List<Event> events, String failure, EsqlLookupPlan lookups) {
        var report = new StringBuilder("""
                # Перенос ESQL-потока

                Краткая сводка без исходных фрагментов: [flow-diagnostics.md](flow-diagnostics.md).
                Ниже приведены фрагменты ESQL и значения из исходника. Не пересылайте полный файл без проверки.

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
        var database = events.stream().filter(EsqlFlowReport::isDatabase).toList();
        if (lookups != null && !lookups.hooks().isEmpty()) {
            renderLookups(report, lookups);
        }
        if (!database.isEmpty()) {
            report.append("## Ссылки на БД в исходнике\n\n");
            database.forEach(event -> entry(report, event));
        }
        var structure = events.stream().filter(EsqlFlowReport::isStructureCandidate).toList();
        if (!structure.isEmpty()) {
            report.append("## Конструкции для ручной проверки\n\n")
                    .append("Это кандидаты, найденные после сбоя разбора. Порядок исполнения и влияние ")
                    .append("на маппинг не подтверждены.\n\n");
            structure.forEach(event -> entry(report, event));
        }
        var routines = events.stream().filter(EsqlFlowReport::isRoutine).toList();
        if (!routines.isEmpty()) {
            report.append("## Процедуры, функции и вызовы\n\n");
            routines.forEach(event -> entry(report, event));
        }
        report.append("## Остальные операции исходного ESQL\n\n");
        events.stream().filter(event -> !isExit(event) && !isDatabase(event) && !isStructureCandidate(event)
                        && !isRoutine(event))
                .forEach(event -> entry(report, event));
        return report.toString();
    }

    private static void renderLookups(StringBuilder report, EsqlLookupPlan plan) {
        report.append("## Интерфейс справочников\n\n");
        block(report, plan.repositoryType());
        report.append("Передайте в маппер реализацию интерфейса для чтения данных. ")
                .append("SQL, источник данных и транзакции остаются в приложении. ")
                .append("Для THE верните первое значение или строку, при отсутствии результата верните null. ")
                .append("При ключе null маппер пропускает выборку и принимает null для THE или false для EXISTS. ")
                .append("В CALL передаются все входные аргументы, включая null.\n\n")
                .append("Использование ниже относится к выделенному XML-маппингу. ")
                .append("При ветвлении перечислены возможные зависимости, а не трасса одного сообщения.\n\n");
        for (var hook : plan.hooks()) {
            var lookup = hook.lookup();
            report.append("### ").append(hook.method()).append(" · ").append(lookup.position().line())
                    .append(':').append(lookup.position().column()).append("\n\n");
            var details = new StringBuilder(lookup.kind() == LookupKind.PROCEDURE ? "CALL " : "Database.")
                    .append(String.join(".", lookup.table()));
            switch (lookup.kind()) {
                case SCALAR -> details.append("\nРезультат: ").append(lookup.resultColumn()).append(" (String)");
                case EXISTS -> details.append("\nEXISTS (boolean)");
                case PROCEDURE, ROW -> {
                    details.append("\nПервая строка (Map<String, String>), ключи совпадают с именами полей в ESQL.");
                    if (lookup.kind() == LookupKind.PROCEDURE) {
                        details.append("\nРеализуйте выбор запроса и PASSTHRU внутри метода репозитория.");
                    }
                }
            }
            for (int i = 0; i < lookup.keys().size(); i++) {
                var key = lookup.keys().get(i);
                var parameter = "key" + (i + 1);
                var predicate = switch (key.predicate()) {
                    case EQUAL -> key.column() + " = " + parameter;
                    case COMMA_DELIMITED_CONTAINS ->
                            "CONTAINS(',' || " + key.column() + " || ',', ',' || " + parameter + " || ',')";
                };
                details.append("\n").append(parameter).append(": String, ")
                        .append(predicate).append(" ← ").append(keySource(key.value()));
            }
            block(report, details.toString());
            if (hook.uses().isEmpty()) {
                report.append("Связь с итоговым XML или условием в выделенном маппинге не установлена.\n\n");
            } else {
                for (var usage : hook.uses()) {
                    String position = usage.position() == null ? ""
                            : usage.position().line() + ":" + usage.position().column();
                    var description = switch (usage.kind()) {
                        case XML_VALUE -> "Значение может попасть в XML: " + usage.detail();
                        case XML_CHOICE -> "Влияет на выбор значения или наличие XML-поля: " + usage.detail();
                        case IF -> "Используется в условии IF: " + position;
                        case LOOKUP_KEY -> "Влияет на ключ другой выборки: " + usage.detail() + " · " + position;
                        case UNKNOWN -> usage.detail();
                    };
                    block(report, description);
                }
            }
        }
    }

    private static String keySource(Value value) {
        return switch (value) {
            case Text text -> "'" + text.value().replace("'", "''") + "'";
            case Read read -> read.path().root() + ".XMLNSC." + String.join(".", read.path().segments().stream()
                    .map(segment -> segment.namespace().isEmpty() ? segment.name()
                            : "{" + segment.namespace() + "}" + segment.name())
                    .toList());
            case EnvironmentRead read -> read.path().alias() == null ? "Environment." + read.key()
                    : "поле по ссылке Environment: " + read.key();
            case Variable ignored -> "локальная переменная (см. исходное условие отбора ниже)";
            case Coalesce coalesce -> "COALESCE(" + String.join(", ", coalesce.arguments().stream()
                .map(EsqlFlowReport::keySource).toList()) + ")";
            default -> "см. исходное условие отбора ниже";
        };
    }

    private static boolean isRoutine(Event event) {
        return switch (event.kind()) {
            case "ENTRY_ROUTINE", "ROUTINE", "CALL", "ROUTINE_CALL" -> true;
            default -> false;
        };
    }

    private static boolean isStructureCandidate(Event event) {
        return "STRUCTURE_CANDIDATE".equals(event.kind());
    }

    private static boolean isDatabase(Event event) {
        return event.kind().startsWith("DB_");
    }

    private static boolean isExit(Event event) {
        return switch (event.kind()) {
            case "EXIT", "RETURN", "EXCEPTION", "FALLTHROUGH", "ROUTINE_CANDIDATE", "CANDIDATE" -> true;
            default -> false;
        };
    }

    private static void entry(StringBuilder report, Event event) {
        report.append("### ").append(event.kind()).append(" · ").append(event.line()).append(':')
                .append(event.column()).append("\n\n");
        var statement = event.statement().strip();
        if (!event.detail().isEmpty()) {
            report.append(event.detail()).append("\n\n");
        }
        if (event.conditions().isEmpty()) {
            if (!isDatabase(event) && (!isRoutine(event) || "CALL".equals(event.kind()))) {
                report.append(event.kind().endsWith("CANDIDATE") ? "Условие не определено.\n\n" : "Без условия.\n\n");
            }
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
