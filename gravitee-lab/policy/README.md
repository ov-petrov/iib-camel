# Политика Lab Response Header

Политика устанавливает в ответе HTTP Proxy v4 один заголовок `X-Lab-Policy`. Если upstream уже прислал такой заголовок,
метод `set` заменит его значение. Значение по умолчанию — `hello-gravitee`.

| Файл                                                                                                                    | Роль                                                                                                                                                    |
|-------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|
| [plugin.properties](src/main/resources/plugin.properties)                                                               | Объявляет идентификатор `lab-response-header`, Java-класс реализации и поддерживаемую фазу `http_proxy=RESPONSE`. На этот ID ссылается определение API. |
| [schema-form.json](src/main/resources/schemas/schema-form.json)                                                         | Описывает строковое поле `value`, из которого Console строит форму **Header value**.                                                                    |
| [LabResponseHeaderConfiguration.java](src/main/java/ru/petrovov/iib_camel/gravitee/LabResponseHeaderConfiguration.java) | Получает значение из JSON-конфигурации шага flow.                                                                                                       |
| [LabResponseHeaderPolicy.java](src/main/java/ru/petrovov/iib_camel/gravitee/LabResponseHeaderPolicy.java)               | Метод `onResponse` возвращает `Completable`. При исполнении этого этапа Gateway устанавливает заголовок в текущем HTTP-ответе.                          |
| [policy-assembly.xml](src/assembly/policy-assembly.xml)                                                                 | Собирает ZIP с JAR и схемой формы. SDK предоставляет сам Gravitee.                                                                                      |

Из каталога `gravitee-lab` выполните `mvn -f policy/pom.xml clean verify`. Команда запустит модульные тесты и соберёт
`policy/target/lab-response-header.zip`. Версии SDK берутся из BOM Gravitee APIM 4.10.29, целевая версия байткода — Java
21. Как установить и вызвать плагин, описано в [практикуме](../README.md).
