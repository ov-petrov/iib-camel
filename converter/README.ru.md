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
