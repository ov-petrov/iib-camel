# Пробный разбор ESQL через EXXETA

Независимый эксперимент для [EXXETA esql-frontend](https://github.com/EXXETA/sonar-esql-plugin/tree/5a71b1c0adf68bdc615de05eb52b760e903a9fee/esql-frontend), Apache-2.0. SonarQube не запускается. Обычная сборка `converter/pom.xml` этот модуль не включает: генерация Java, две XSD и отчёт `--split-flow` продолжают использовать штатный разборщик.

Пробник читает файлы UTF-8 и выводит виды узлов и их позиции. Для многострочного узла указывает последнюю строку; для распознанной выборки отмечает наличие `WHERE`. Исходные выражения, литералы и имена таблиц в вывод не попадают, но выводится имя входного файла. Пробник не вызывает IIB/ACE, не подключается к БД и не проверяет эквивалентность XML.

## Сборка и запуск

Нужны Git, JDK 25 для команд ниже и Maven. Выполнять из корня `iib-camel`. Фиксированный коммит EXXETA собирается в отдельный локальный репозиторий Maven, потому что upstream-артефакт называется `0.0.1-SNAPSHOT`. Используйте пустые временные каталоги, чтобы не подхватить другую сборку с таким же номером.

PowerShell:

```powershell
$upstream = Join-Path $env:TEMP 'iib-exxeta-src'
$cache = Join-Path $env:TEMP 'iib-exxeta-maven'
$probe = 'converter/experiments/exxeta-frontend'
git clone https://github.com/EXXETA/sonar-esql-plugin.git $upstream
git -C $upstream checkout --detach 5a71b1c0adf68bdc615de05eb52b760e903a9fee
mvn -B "-Dmaven.repo.local=$cache" -f "$upstream/pom.xml" -pl esql-frontend -am '-Dmaven.test.skip=true' '-Dcheckstyle.skip=true' install
mvn -B "-Dmaven.repo.local=$cache" -f "$probe/pom.xml" clean verify
java -jar "$probe/target/exxeta-frontend-pilot-jar-with-dependencies.jar" "$probe/fixtures/combined.esql"
```

JAR создан под Java 21. Для запуска на Java 21 или 25 достаточно самого JAR; Maven и checkout EXXETA нужны для сборки. Можно передать несколько файлов. Код возврата `0` означает, что все файлы разобраны, `1` — найдена синтаксическая ошибка, `2` — файл не прочитан или произошла ошибка пробника. Ошибка в одном файле не мешает разобрать следующий.

## Что удалось проверить

| Пример | Что вернул EXXETA |
| --- | --- |
| `combined.esql` | Узлы для `REFERENCE TO`, `CREATE … AS`, `CALL`, `DECLARE … ROW`, выборки из БД с `WHERE`, цикла `FOR`, `SET … VALUE`, индекса, `TRIM` и `SUBSTRING`. Вспомогательная процедура после `Main` видна отдельно. |
| `single-statement-routine.esql` | Функция с однооператорным телом `RETURN …;` без `BEGIN/END` распознана отдельно от `Main`. |
| `broken-then-valid.esql` | Выдаёт первую ошибку на строке 3 и **не возвращает частичное дерево**. Не показывает ни последующий правильный цикл, ни вторую ошибку в том же файле. |
| Тестовые ESQL из `converter/cli/src/test/resources/esql/mapping/{plain,soap}` | Оба файла разбираются. |

Проверено на Linux: сборка с JDK 25, запуск JAR с Java 21. Нативный запуск на Windows не проверялся. Разбор синтаксиса не определяет, куда указывает ссылка в момент исполнения и из какого присваивания пришло конечное значение. Для следующего шага стоит передавать распознанные узлы в общий план маппинга, оставляя штатную инвентаризацию как резерв после ошибки разбора.
