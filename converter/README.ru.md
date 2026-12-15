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

Автоматически переносятся скалярные строковые присваивания из входного XML, строк и
поддерживаемого `COALESCE`, включая целиком понятные `IF/ELSE`. При нераспознанном
операторе или отсутствии привязки к XSD остаётся отдельный `todoN(input, current)`
с конструкцией и диапазоном строк ESQL. Заглушка возвращает `null`, то есть сохраняет
текущий (возможно, пустой) DTO. При реализации метод может изменить DTO или вернуть
замену. Черновик не обещает соответствие обязательным полям XSD или выполнению в IIB.
Поля вне автоматического профиля, например числовые элементы, не мешают перенести
доступные соседние строковые поля: для ссылающихся на них операций остаётся TODO.

Неизвестная ветка не переводится по частям. Если в ней возможен ранний выход, либо
встречается `PROPAGATE`, последующий участок отмечается для ручного переноса, а не
выполняется безусловно и не склеивается с другим документом.
