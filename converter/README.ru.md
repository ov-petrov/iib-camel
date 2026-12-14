# CLI-конвертер IIB → Camel / Java

[English](README.md) · [Корневой README](../README.ru.md)

Все три Maven-модуля конвертера находятся здесь:

| Модуль | Назначение |
| --- | --- |
| [core](core/) | Разбор ESQL, модель XML-маппинга и анализ выходов Compute. |
| [xsd-tool](xsd-tool/README.ru.md) | JAXB DTO и метаданные полей из XSD; есть отдельный CLI для генерации DTO и примеров XML. |
| [cli](cli/) | Команды `analyze`, `convert` и `esql-mapstruct`. |

### Собрать и запустить

Из корня репозитория, с JDK 25:

```bash
mvn -B -f converter/pom.xml verify
java -jar converter/cli/target/converter.jar --help
```

Эта сборка не запускает сборку `runtime`, `runtime-lite` или `compatibility-tests`.
Готовый `converter.jar` содержит зависимости и запускается отдельно от репозитория.
Сам `xsd-tool` можно [собрать отдельно на JDK 21](xsd-tool/USAGE.ru.md).

- [ESQL + две XSD → DTO, MapStruct и отчёт](../docs/esql-mapstruct-profile.ru.md)
- [Примеры команды analyze](../examples/analyze/README.ru.md)
- [Проверки совместимости с legacy-runtime](../compatibility-tests/README.ru.md)
