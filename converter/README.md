# IIB to Camel / Java converter CLI

[Русский](README.ru.md) · [Repository README](../README.md)

The converter has three Maven modules in this directory:

| Module | Purpose |
| --- | --- |
| [core](core/) | ESQL parsing, the XML mapping model, and Compute exit analysis. |
| [xsd-tool](xsd-tool/README.ru.md) | XSD-to-JAXB generation and field metadata, with a separate CLI for DTOs and sample XML. |
| [cli](cli/) | The `analyze`, `convert`, and `esql-mapstruct` commands. |

### Build and run

From the repository root, using JDK 25:

```bash
mvn -B -f converter/pom.xml verify
java -jar converter/cli/target/converter.jar --help
```

This build excludes `runtime`, `runtime-lite`, and `compatibility-tests`. The resulting
`converter.jar` includes its dependencies and can run outside the checkout.
You can also [build xsd-tool on its own with JDK 21](xsd-tool/USAGE.ru.md).

- [ESQL and two XSDs to DTOs, MapStruct, and a report](../docs/esql-mapstruct-profile.ru.md)
- [Analysis examples](../examples/analyze/README.ru.md)
- [Legacy runtime compatibility tests](../compatibility-tests/README.ru.md)
