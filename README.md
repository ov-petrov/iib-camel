# iib-camel

> [Русская версия](README.ru.md)

## Contents

- [Repository layout](#repository-layout)
- [Converter features](#what-it-does)
- [Converter and runtime architecture](#architecture)
- [Build](#build)
- [CLI examples](#cli-examples)
- [Documentation](#documentation)
- [License](#license)

## Repository layout

The repository contains an IIB/ACE converter, integration runtimes, and labs for Kafka Connect and API management.

| Directory | Contents |
|---|---|
| [converter/](converter/) | Java 25 CLI for IIB/ACE analysis and supported-subset conversion. Source code is in `src/main`, with tests and synthetic inputs in `src/test`. |
| [runtime/](runtime/README.ru.md) | Java 21 Spring Boot and Camel runtime with transport components, PostgreSQL delivery, integration modules and an executable application. |
| [runtime-lite/](runtime-lite/README.ru.md) | Java 21 Spring Boot runtime with JMS input, Java handlers, a PostgreSQL inbox/outbox, and JMS/Kafka outputs. The [XSD tool](runtime-lite/xsd-tool/README.ru.md) generates Java DTOs and sample XML. |
| [compatibility-tests/](compatibility-tests/README.ru.md) | Java 25 converter regression tests. The `legacy-runtime` module runs freshly generated artifacts and checks their behavior. |
| [kafka-connect-bridge/](kafka-connect-bridge/README.md) | Kafka Connect routes for PostgreSQL, IBM MQ, Artemis and Kafka, with Jikkou configuration, worker image build, and Kubernetes/K3s manifests. |
| [gravitee-lab/](gravitee-lab/README.md) | Gravitee API Management lab with a sample HTTP API, a custom Java policy and smoke tests. |
| [deploy/](deploy/README.ru.md) | Docker Compose configurations for Artemis and IBM MQ, plus pilot deployment instructions. |
| [examples/](examples/analyze/README.ru.md) | Sample IIB inputs and commands for flow analysis and queue and topic inventory. |
| [docs/](docs/) | Requirements, testing strategy, migration guides, design notes and implementation progress. |
| [.github/](.github/workflows/maven.yml) | GitHub Actions Maven checks with separate jobs for each Java version. |

Some local worktrees may also contain an optional `confluent-platform/` lab for Kafka, Schema Registry and REST Proxy.

## What it does

The `analyze` command reads `.msgflow`, `.subflow`, and `.esql` inputs. It writes flow diagrams and reports, plus an ESQL module inventory when ESQL is present. The `convert` command generates Camel XML routes, Java beans for the supported ESQL subset, and a conversion report.

The ESQL profile supports a limited set of Compute `Main` functions, including selected `SET` operations, conditional branches, expressions, and explicit casts. Unsupported or incomplete ESQL is reported and its generated bean stops before running business operations. The converter also generates models for a subset of XSD and JSON Schema and MapStruct processors for simple same-type XMLNSC field moves in IBM `.map` files. These features do not cover full ESQL, ULM, or IBM Mapping semantics. `convert` applies a strict readiness gate by default; unsupported or ambiguous project features need review before using generated routes. See [implementation progress](docs/implementation-progress.ru.md), the [pilot profile](docs/pilot-profile.ru.md), and the [deployment guide](deploy/README.ru.md) for the supported limits and required runtime checks.

This is an experimental migration aid, not a complete IIB/ACE parser or a production migration service. Generated output must be reviewed and validated against the source application and target environment. The converter and integration runtime are independent Maven projects with separate JDK requirements; the runtime is not the legacy execution environment used by compatibility tests.

## Architecture

The Java 25 converter analyzes IIB/ACE inputs and generates artifacts
for a supported subset. The full Java 21 runtime uses Spring Boot and Camel. A separate Java 21 `runtime-lite` provides
JMS input, Java processors, and a PostgreSQL outbox with JMS/Kafka outputs, without Camel. Neither runtime loads
converter output automatically. Business behavior must be reviewed and implemented in Java modules.

The root Maven reactor includes the converter, runtime, runtime-lite, and compatibility-test projects. The runtime also has its own
parent POM and reactor under `runtime/`, which sets its Java 21 compiler target and manages its modules.

| Runtime module | Responsibility |
|---|---|
| `runtime/runtime-core/` | Camel transports, XML support and message envelopes. |
| `runtime/runtime-delivery/` | PostgreSQL inbox/outbox delivery services and persistence. |
| `runtime/modules/example-module/` | Example Java handler and Camel XML route that passes the payload as bytes. |
| `runtime/runtime-app/` | Spring Boot application that wires the runtime libraries and integration modules. |

```mermaid
flowchart TB
    subgraph converter_project["Converter · Java 25"]
        direction TB
        sources["IIB / ACE inputs"] --> cli["converter"]
        cli --> generated["Reports, Camel XML and Java"]
        legacy["compatibility-tests<br/>legacy-runtime"] -.-> cli
    end
    subgraph runtime_project["Runtime · Java 21"]
        direction TB
        app["runtime-app"]
        example["modules/example-module"]
        delivery["runtime-delivery"]
        core["runtime-core"]
        app -.-> example
        app -.-> delivery
        app -.-> core
        example -.-> delivery
        delivery -.-> core
    end
    subgraph runtime_lite_project["Runtime Lite · Java 21"]
        direction TB
        jms["JMS input"] --> processor["MessageProcessor"]
        processor --> outbox["PostgreSQL outbox"]
        publisher["MessagePublisher"] --> outbox
        outbox --> senders["JMS / Kafka"]
    end
```

Dashed arrows show Maven dependencies within the full runtime. Runtime Lite and the converter build independently, with
no automatic artifact handoff between them. See the [runtime guide](runtime/README.ru.md) for the full runtime's module
model, configuration, delivery behavior, and startup instructions.

See the separate [Runtime Lite guide (RU)](runtime-lite/README.ru.md) for processor registration, configuration, build,
delivery behavior, and current limits.

## Build

Requirements: Maven 3.9 or newer, JDK 25 for the converter and compatibility tests, and JDK 21 for both runtimes.

Build the converter and its legacy compatibility tests from the repository root:

```sh
mvn -B -f pom.xml -pl converter,compatibility-tests/legacy-runtime -am verify
```

Build the independent runtime from its own parent project:

```sh
mvn -B -f runtime/pom.xml verify
```

Build JMS Runtime Lite independently:

```sh
mvn -B -f runtime-lite/pom.xml verify
```

The converter JAR is created at `converter/target/converter.jar`. Runtime requirements, startup, offline operation, PostgreSQL delivery, and transport settings are described in [runtime documentation](runtime/README.ru.md).

## CLI examples

Inventory queues/topics and flow links from `.msgflow`/`.subflow`, keeping ESQL as opaque handler references:

```sh
java -jar converter/target/converter.jar analyze --inventory \
  --input examples/analyze/inventory --output output/inventory
```

Start with `system-overview.md`; CSV, JSON, and individual flow reports are written alongside it.
[Example and analysis limitations (RU)](examples/analyze/inventory/README.ru.md).

Analyze the included demonstration inputs and write Mermaid, AsciiDoc, and Markdown reports:

```sh
java -jar converter/target/converter.jar analyze \
  --input examples/analyze/system \
  --output target/manual-analysis \
  --format all
```

Convert the included test corpus to Camel XML and Java output:

```sh
java -jar converter/target/converter.jar convert \
  --input converter/src/test/resources/corpus \
  --output target/converted
```

Generated artifacts are written to the selected output directory. Review the command report and any unsupported-operation diagnostics before using the results.

## Documentation

- [Functional requirements](docs/functional-requirements.en.md)
- [Testing strategy](docs/test-strategy.en.md)
- [Implementation progress (RU)](docs/implementation-progress.ru.md)
- [Runtime Lite guide (RU)](runtime-lite/README.ru.md)
- [Manual analysis examples (RU)](examples/analyze/README.ru.md)

## License

This project is licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for attribution information.
