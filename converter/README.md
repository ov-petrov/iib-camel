# IIB to Camel / Java converter CLI

[Русский](README.ru.md)

Copy `converter/` as a standalone Maven project. Its root POM does not inherit from the
repository or Spring Boot. It imports the Spring Boot BOM, and its modules inherit shared
settings only from the local `pom.xml`.

| Directory | Purpose |
| --- | --- |
| [core](core/) | ESQL parsing, the XML mapping model, and Compute exit analysis. |
| [xsd-tool](xsd-tool/README.ru.md) | XSD-to-JAXB generation and field metadata, with a separate CLI for DTOs and sample XML. |
| [cli](cli/) | The `analyze`, `convert`, and `esql-mapstruct` commands. |
| [examples](examples/) | Synthetic flows, explicit MapStruct bindings, and example XML schemas. |

### Build and run

From `converter/`, with JDK 25 and Maven 3.9+:

```bash
mvn -B verify
java -jar cli/target/converter.jar analyze --inventory \
  --input examples/analyze/inventory --output target/inventory
```

The resulting `cli/target/converter.jar` includes its dependencies and can run outside the checkout.
You can also [build xsd-tool on its own with JDK 21](xsd-tool/USAGE.ru.md).

- [ESQL and two XSDs to DTOs, MapStruct, and a report](docs/esql-mapstruct-profile.ru.md)
- [Analysis examples](examples/analyze/README.ru.md)
- [License](legal/apache-2.0.txt) · [Attribution](legal/attribution.txt)

In a full checkout, artifacts use the repository root’s `LICENSE` and `NOTICE`.
An isolated copy uses the matching files linked above; CI checks that both copies agree.
