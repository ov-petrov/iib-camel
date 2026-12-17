# iib-camel

<p align="center">
  <img src="docs/assets/iib-camel-hamster.png" alt="A tufted hamster sitting on a pile of peanuts" width="160">
</p>

Tools for migrating **IBM Integration Bus / App Connect Enterprise** integrations to Java,
Spring Boot, and Apache Camel. The converter helps inventory existing flows and prepare migration
artifacts. The applications that run integrations are built separately.

[Русская версия](README.ru.md)

## Contents

- [Capabilities](#capabilities)
- [Quick start](#quick-start)
- [Project layout](#project-layout)
- [Documentation](#documentation)
- [License](#license)

## Capabilities

| Command | What it does |
| --- | --- |
| `analyze` | Creates diagrams and reports from `.msgflow`, `.subflow`, and `.esql`. Use `--inventory` to map queues, topics, and relationships. |
| `convert` | Generates Camel XML, Java handlers for supported constructs, and a report that flags limitations. |
| `esql-mapstruct` | Takes ESQL and two XSDs, then generates input and output JAXB DTOs and a `@Mapper` source file. Use `--split-flow` to report routing, headers, and calls separately in `flow-report.md`. |

This is a migration tool, not a replacement for IIB/ACE. It supports a
[bounded ESQL/XMLNSC profile](converter/docs/esql-mapstruct-profile.ru.md). The runtime does not load generated
code automatically. Compare behavior with the original flow before migration.

## Quick start

Build just the converter toolchain with JDK 25; neither runtime is built by this command.

From the repository root, with **Maven 3.9+ and JDK 25**:

```sh
mvn -B -f converter/pom.xml package
java -jar converter/cli/target/converter.jar analyze --inventory \
  --input converter/examples/analyze/inventory --output target/inventory
```

Generate a MapStruct mapper from ESQL and two XSDs:

```sh
fixtures=converter/cli/src/test/resources/esql/mapping/soap
java -jar converter/cli/target/converter.jar esql-mapstruct \
  --input "$fixtures/map.esql" \
  --source-xsd "$fixtures/source.xsd" --target-xsd "$fixtures/target.xsd" \
  --output target/esql-generated
```

[Mapper generation and build guide](converter/docs/esql-mapstruct-profile.ru.md) ·
[Analysis examples](converter/examples/analyze/README.ru.md)

## Project layout

| Directory | Purpose |
| --- | --- |
| [converter/](converter/README.md) | Self-contained conversion build: ESQL parsing in `core`, JAXB DTO generation in `xsd-tool`, and the command-line app in `cli`. |
| [runtime](runtime/README.ru.md) | Standalone Spring Boot + Camel runtime on JDK 21. |
| [runtime-lite](runtime-lite/README.ru.md) | Smaller runtime without Camel: JMS input, Java handlers, and PostgreSQL inbox/outbox with JMS and Kafka outputs. JDK 21. |
| [compatibility-tests](compatibility-tests/README.ru.md) | Executes freshly generated artifacts and checks their behavior. JDK 25. |
| [kafka-connect-bridge](kafka-connect-bridge/README.md), [gravitee-lab](gravitee-lab/README.md), and [deploy](deploy/README.ru.md) | Separate labs and deployment guides. |

## Documentation

- [Pilot migration profile](docs/pilot-profile.ru.md)
- [Implementation status and limitations](docs/implementation-progress.ru.md)
- [Test strategy](docs/test-strategy.ru.md) and [GitHub Actions](.github/workflows/maven.yml)

## License

[Apache License 2.0](LICENSE) · [NOTICE](NOTICE)
