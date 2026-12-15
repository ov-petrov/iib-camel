package ru.petrovov.iib_camel.converter.cli;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlFlowProjection.Event;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMappingGapInventory;

final class EsqlMappingDiagnostics {

    private static final Pattern LOCATION = Pattern.compile("^ESQL (\\d+):(\\d+)\\b");
    private static final Pattern RELATED_LOCATION = Pattern.compile("(\\d+):(\\d+)");
    private static final int SHOWN_LOCATIONS = 10;

    private enum Issue {
        READ_ESQL("Чтение ESQL", "Полный разбор невозможен; проверьте кавычки и комментарии."),
        STRUCTURE("Структура ESQL", "Разбор остановился; остальные найденные конструкции не подтверждены."),
        EARLY_EXIT("Досрочный выход в ветке", "Нельзя объединить пути с разными изменениями документа."),
        DISTINCT_OUTPUTS("Разные выходные документы", "Эти фазы нельзя объединить в один XML-маппинг."),
        CALL_EFFECT("Зависимость от вызова", "Вызов даёт значение или может изменить данные маппинга."),
        DB_WRITE("Запись в БД", "Генератор поддерживает только чтение справочников."),
        DB_DYNAMIC("Динамический SQL", "Нельзя подтвердить, что запрос только читает."),
        XSD_PATH("Привязка к XSD", "Проверьте корневой элемент, пространства имён, типы и обязательность полей."),
        GENERATION("Генерация маппера", "Первый сбой разбора или проверки маппинга описан в полном отчёте."),
        UNSUPPORTED("Неперенесённая операция", "Маппер остановлен: возможная потеря значения или структуры XML."),
        ROW("Локальная ROW", "Локальное дерево и наборы строк пока не переводятся."),
        SELECT_DATABASE("SELECT из БД", "Проверьте условия отбора и получателя. Многострочные выборки вне профиля."),
        SELECT_TREE("SELECT по дереву", "Отбор и построение списка из XML пока не переводятся автоматически."),
        SELECT("SELECT", "Источник и форма результата не определены на поверхностном проходе."),
        FIELD_VALUE("SET … VALUE", "Скалярную запись нужно отличать от замены или удаления узла."),
        INDEXED_WRITE("Запись по индексу", "Проверьте, обновляется существующий элемент или добавляется новый."),
        STRING_FUNCTION("Строковая функция", "Проверьте функцию и её влияние на XML или выбор ветки."),
        REFERENCE_MOVE("MOVE ссылки", "После перемещения нужно установить, куда указывает ссылка."),
        CALL_MANUAL("CALL", "Тело вызова не генерируется автоматически."),
        DB_MANUAL("Чтение из БД", "Связь с выходным XML нужно сверить с полным отчётом.");

        private final String label;
        private final String action;

        Issue(String label, String action) {
            this.label = label;
            this.action = action;
        }
    }

    private EsqlMappingDiagnostics() {
    }

    static String render(String esql, List<Event> events, boolean generated, String compilerFailure) {
        var report = new StringBuilder("# Сводка XML-конвертации\n\n")
                .append(generated ? "Маппер: **сгенерирован**.\n\n" : "Маппер: **не сгенерирован**.\n\n")
                .append("Позиции: строка:столбец. Здесь нет исходного кода, имён полей, условий и значений. ")
                .append("Полные причины и исходные фрагменты: flow-report.md.\n\n");
        var blocking = new EnumMap<Issue, Set<Position>>(Issue.class);
        var exits = new LinkedHashSet<Position>();
        var candidates = new EnumMap<Issue, Set<Position>>(Issue.class);
        var manual = new EnumMap<Issue, Set<Position>>(Issue.class);
        for (var event : events) {
            var position = new Position(event.line(), event.column());
            switch (event.kind()) {
                case "UNSAFE" -> {
                    var issue = classify(event);
                    add(blocking, issue, position);
                    if (issue == Issue.EARLY_EXIT) {
                        var matches = RELATED_LOCATION.matcher(event.detail());
                        while (matches.find()) {
                            exits.add(new Position(Integer.parseInt(matches.group(1)), Integer.parseInt(matches.group(2))));
                        }
                    }
                }
                case "DB_WRITE" -> add(blocking, Issue.DB_WRITE, position);
                case "FALLTHROUGH" -> add(blocking, Issue.EARLY_EXIT, position);
                case "CALL", "ROUTINE_CALL" -> add(manual, Issue.CALL_MANUAL, position);
                case "DB_MANUAL" -> add(manual, Issue.DB_DYNAMIC, position);
                case "DB_REFERENCE" -> {
                    if (!generated) {
                        add(candidates, Issue.DB_MANUAL, position);
                    }
                }
                default -> {
                }
            }
        }

        if (compilerFailure != null) {
            var match = LOCATION.matcher(compilerFailure);
            Position position = match.find()
                    ? new Position(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2))) : null;
            boolean xsd = compilerFailure.contains(" XSD ") || compilerFailure.startsWith("XSD")
                    || compilerFailure.startsWith("Required target");
            add(blocking, xsd ? Issue.XSD_PATH : Issue.GENERATION, position);
        }
        if (!generated && blocking.isEmpty()) {
            add(blocking, Issue.GENERATION, null);
        }

        if (!generated) {
            var inventory = EsqlMappingGapInventory.scan(esql);
            inventory.candidates().forEach(candidate -> add(candidates, lexical(candidate.kind()), candidate.position()));
            if (inventory.unreadableFrom() != null) {
                add(blocking, Issue.READ_ESQL, inventory.unreadableFrom());
            }
        }
        section(report, "Блокирует генерацию", blocking);
        if (!exits.isEmpty()) {
            report.append("Связанные позиции выхода из ветки: ").append(locations(exits)).append(".\n\n");
        }
        if (!candidates.isEmpty()) {
            report.append("## Кандидаты на проверку\n\n")
                    .append("Найдены по тексту файла после сбоя. Это не доказанные ошибки: ")
                    .append("часть операций может быть поддержана или не участвовать в маппинге.\n\n");
            entries(report, candidates);
        }
        section(report, "Вне автоматического переноса", manual);
        if (generated && manual.isEmpty()) {
            report.append("Подтверждённых препятствий в выделенном маппинге нет. ")
                    .append("Эквивалентность выполнения в IIB/ACE не проверялась.\n");
        }
        return report.toString();
    }

    private static Issue classify(Event event) {
        String reason = event.statement().toUpperCase(Locale.ROOT);
        if (event.detail().startsWith("Ошибка чтения")) {
            return Issue.READ_ESQL;
        }
        if (event.detail().startsWith("Полный структурный разбор")) {
            return Issue.STRUCTURE;
        }
        if (reason.startsWith("ABRUPT EXIT")) {
            return Issue.EARLY_EXIT;
        }
        if (reason.startsWith("CANNOT MERGE DISTINCT") || reason.startsWith("FULL MESSAGE COPY")) {
            return Issue.DISTINCT_OUTPUTS;
        }
        if (reason.startsWith("CALL ") || reason.startsWith("В CALL ") || reason.contains("РЕЗУЛЬТАТ ВЫЗОВА НУЖЕН")
                || reason.startsWith("ВЛИЯНИЕ ВЫЗОВА")) {
            return Issue.CALL_EFFECT;
        }
        return Issue.UNSUPPORTED;
    }

    private static Issue lexical(EsqlMappingGapInventory.Kind kind) {
        return switch (kind) {
            case ROW -> Issue.ROW;
            case SELECT_DATABASE -> Issue.SELECT_DATABASE;
            case SELECT_TREE -> Issue.SELECT_TREE;
            case SELECT -> Issue.SELECT;
            case FIELD_VALUE -> Issue.FIELD_VALUE;
            case STRING_FUNCTION -> Issue.STRING_FUNCTION;
            case INDEXED_WRITE -> Issue.INDEXED_WRITE;
            case CALL -> Issue.CALL_MANUAL;
            case REFERENCE_MOVE -> Issue.REFERENCE_MOVE;
        };
    }

    private static void add(Map<Issue, Set<Position>> bucket, Issue issue, Position position) {
        var positions = bucket.computeIfAbsent(issue, ignored -> new LinkedHashSet<>());
        if (position != null) {
            positions.add(position);
        }
    }

    private static void section(StringBuilder report, String title, Map<Issue, Set<Position>> group) {
        if (!group.isEmpty()) {
            report.append("## ").append(title).append("\n\n");
            entries(report, group);
        }
    }

    private static void entries(StringBuilder report, Map<Issue, Set<Position>> group) {
        group.forEach((issue, positions) -> {
            report.append("- **").append(issue.label).append("**");
            if (!positions.isEmpty()) {
                report.append(" · ").append(locations(positions));
            }
            report.append(": ").append(issue.action).append('\n');
        });
        report.append('\n');
    }

    private static String locations(Set<Position> positions) {
        var sorted = new ArrayList<>(positions);
        sorted.sort(Comparator.comparingInt(Position::line).thenComparingInt(Position::column));
        String shown = String.join(", ", sorted.stream().limit(SHOWN_LOCATIONS).map(p -> p.line() + ":" + p.column())
                .toList());
        return sorted.size() > SHOWN_LOCATIONS ? shown + " (всего " + sorted.size() + ")" : shown;
    }
}
