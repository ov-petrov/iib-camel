# CLI-конвертер IIB → Camel / Java

[English](README.md)

Каталог `converter/` можно скопировать целиком и собирать как отдельный Maven-проект:
корневой POM этого каталога не наследует POM репозитория или Spring Boot. Версии зависимостей
задаёт Spring Boot BOM, а подмодули наследуют общие настройки только из локального `pom.xml`.

| Каталог | Назначение |
| --- | --- |
| [core](core/) | Разбор ESQL, модель XML-маппинга и анализ выходов Compute. |
| [xsd-tool](xsd-tool/README.ru.md) | JAXB DTO и метаданные полей из XSD; есть отдельный CLI для генерации DTO и примеров XML. |
| [cli](cli/) | Команды `analyze`, `convert` и `esql-mapstruct`. |
| [examples](examples/) | Синтетические потоки, ручные привязки MapStruct и схемы для примеров. |

### Собрать и запустить

Из каталога `converter/`, с JDK 25 и Maven 3.9+:

```bash
mvn -B verify
java -jar cli/target/converter.jar analyze --inventory \
  --input examples/analyze/inventory --output target/inventory
```

Готовый `cli/target/converter.jar` содержит зависимости и запускается отдельно от проекта.
Сам `xsd-tool` можно [собрать на JDK 21](xsd-tool/USAGE.ru.md).

- [ESQL + две XSD → DTO, MapStruct и отчёт](docs/esql-mapstruct-profile.ru.md)
- [Примеры команды analyze](examples/analyze/README.ru.md)
- [Лицензия](legal/apache-2.0.txt) · [Уведомления об авторских правах](legal/attribution.txt)

### Кириллица в консоли Windows

CLI использует кодировки стандартных потоков JVM (для вывода и ошибок отдельно).
Файлы отчётов и исходники остаются в UTF-8. Если терминал и настроенная кодировка JVM
не совпадают, в `cmd.exe` можно переключить консоль на UTF-8 перед запуском:

```bat
chcp 65001
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar cli\target\converter.jar --help
```

### Черновой маппер с TODO

```powershell
java -jar .\converter\cli\target\converter.jar esql-mapstruct --draft-mapper `
  --input '.\work.esql' --source-xsd '.\source.xsd' --target-xsd '.\target.xsd' `
  --output '.\draft-out'
```

Используйте новый выходной каталог. Режим создаёт DTO и отдельный MapStruct-класс
`EsqlMapperDraft` (входной метод `mapDraft`), а также `draft-report.md`. Обычные режимы
не смягчаются и не используют этот класс.

Автоматически переносятся прямые присваивания из входного XML в выходной, в том числе
по вложенным путям и через `DECLARE … REFERENCE TO`. Имена XML с дефисами в двойных
кавычках и переносы строк в `SET` не мешают этому. Например:

```sql
DECLARE InDetail REFERENCE TO InputRoot.XMLNSC.Source.Detail;
DECLARE OutDoc REFERENCE TO OutputRoot.XMLNSC.Result;
SET OutDoc.Address.PlaceName =
    InDetail."Full-Address"."Place-Name";
```

Когда несколько прямых присваиваний связывают одни и те же вложенные DTO, генератор
выделяет их в отдельный метод MapStruct. Родительский метод передаёт дочерний DTO
целиком, а внутри дочернего используются относительные имена полей. Если значения
приходят из разных ветвей входного XML или объединение изменило бы порядок и
результат записи, генератор оставляет отдельные правила.

Сложные операции не превращают соседние прямые присваивания в TODO. Для ручной
реализации остаются методы `todoN(input, current)` с конструкцией и диапазоном строк
ESQL. Заглушка возвращает `null`, то есть сохраняет текущий DTO; при реализации метод
может изменить DTO или вернуть замену. `draft-report.md` отдельно показывает число
перенесённых XML-присваиваний и число TODO. Ноль присваиваний не означает успешный маппинг.

Неизвестная ветка не переводится по частям. После условного раннего выхода черновик
показывает продолжение, а решение о выходе вынесено в `continueAfterN` (заглушка по
умолчанию продолжает выполнение). `PROPAGATE` остаётся ручным, но сам по себе не
останавливает разбор последующих полей. Если явная замена или удаление
`OutputRoot.XMLNSC` разделяет два участка маппинга, следующий документ получает
отдельный `mapDraftPhaseN`, а не смешивается с предыдущим. Черновик не обещает
соответствие всем обязательным полям XSD или выполнению в IIB.
