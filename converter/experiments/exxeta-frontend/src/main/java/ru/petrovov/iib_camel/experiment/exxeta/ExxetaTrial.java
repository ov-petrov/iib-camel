package ru.petrovov.iib_camel.experiment.exxeta;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

final class ExxetaTrial {

    private static final List<String> REQUIRED = List.of("--converter", "--input", "--source-xsd", "--target-xsd",
            "--output");
    private static final List<String> OPTIONAL = List.of("--source-root", "--target-root", "--package", "--mapper");
    private static final int POSITIONS_PER_KIND = 10;

    @FunctionalInterface
    interface Converter {
        int run(List<String> command) throws IOException, InterruptedException;
    }

    private ExxetaTrial() {
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (Runtime.version().feature() < 25) {
            err.println("Trial requires JDK 25 for converter.jar; standalone EXXETA syntax probing runs on Java 21.");
            return 2;
        }
        return run(args, out, err, command -> {
            var process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try {
                return process.waitFor();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                throw e;
            }
        });
    }

    static int run(String[] args, PrintStream out, PrintStream err, Converter converter) {
        Path staging = null;
        try {
            var options = parseOptions(args);
            var target = Path.of(options.get("--output")).toAbsolutePath().normalize();
            var launcher = Path.of(options.get("--converter")).toAbsolutePath().normalize();
            if (target.getParent() == null || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("--output must be a new directory");
            }
            if (!Files.isRegularFile(launcher)) {
                throw new IllegalArgumentException("--converter must point to a built converter JAR");
            }

            var input = Path.of(options.get("--input")).toAbsolutePath().normalize();
            var syntax = ExxetaProbe.inspect(input);
            staging = Files.createTempDirectory(Files.createDirectories(target.getParent()), ".esql-trial-");
            var bundle = staging.resolve("result");
            var command = new ArrayList<>(List.of(javaExecutable(), "-jar", launcher.toString(),
                    "esql-mapstruct", "--split-flow", "--output", bundle.toString()));
            for (var flag : List.of("--input", "--source-xsd", "--target-xsd")) {
                command.add(flag);
                command.add(Path.of(options.get(flag)).toAbsolutePath().normalize().toString());
            }
            for (var flag : OPTIONAL) {
                if (options.containsKey(flag)) {
                    command.add(flag);
                    command.add(options.get(flag));
                }
            }

            int exit = converter.run(List.copyOf(command));
            Files.createDirectories(bundle);
            var summary = bundle.resolve("esql-syntax.md");
            Files.writeString(summary, render(syntax, exit, Files.isRegularFile(bundle.resolve("flow-diagnostics.md"))),
                    StandardOpenOption.CREATE_NEW);
            Files.move(bundle, target);
            out.println(target);
            return exit;
        } catch (IllegalArgumentException e) {
            err.println("Trial arguments: " + e.getMessage());
            return 2;
        } catch (IOException e) {
            err.println("Trial file or process error: " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("Trial interrupted");
            return 2;
        } finally {
            if (staging != null) {
                removeStaging(staging, err);
            }
        }
    }

    private static Map<String, String> parseOptions(String[] args) {
        var options = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.length; i += 2) {
            var flag = args[i];
            if (!REQUIRED.contains(flag) && !OPTIONAL.contains(flag)) {
                throw new IllegalArgumentException("unknown option; use --converter, --input, --source-xsd, --target-xsd and --output");
            }
            if (i + 1 >= args.length || args[i + 1].isBlank() || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("missing value for " + flag);
            }
            if (options.putIfAbsent(flag, args[i + 1]) != null) {
                throw new IllegalArgumentException("repeated option " + flag);
            }
        }
        for (var flag : REQUIRED) {
            if (!options.containsKey(flag)) {
                throw new IllegalArgumentException("missing option " + flag);
            }
        }
        return options;
    }

    private static String render(ExxetaProbe.Inspection syntax, int exit, boolean diagnosticExists) {
        var text = new StringBuilder("# Сверка разбора полного ESQL\n\n")
                .append("- EXXETA: ").append(syntax.description()).append('\n')
                .append("- Конвертер: код возврата ").append(exit)
                .append(diagnosticExists ? "; подробный статус маппинга в flow-diagnostics.md." : "; сводка конвертера не создана.")
                .append("\n\n")
                .append("Оба инструмента получили один исходный файл без удаления конструкций. ")
                .append("PARSE_ERROR означает, что грамматика EXXETA остановилась, а не что IBM IIB отклонил файл. ")
                .append("Распознанный узел не означает, что его поведение уже переводится в Java.\n\n");
        if (syntax.status() == 0 && exit != 0 && diagnosticExists) {
            text.append("EXXETA принял синтаксис, но генерация не завершилась. ")
                    .append("Причину ищите в сводке конвертера, не удаляйте инструкции только из-за этого статуса.\n\n");
        }
        if (!syntax.findings().isEmpty()) {
            text.append("## Распознанные конструкции\n\n");
            var groups = syntax.findings().stream().collect(Collectors.groupingBy(ExxetaProbe.Finding::kind,
                    LinkedHashMap::new, Collectors.toList()));
            groups.forEach((kind, findings) -> {
                text.append("- ").append(kind).append(" · ");
                text.append(findings.stream().limit(POSITIONS_PER_KIND)
                        .map(f -> f.line() + ":" + f.column())
                        .collect(Collectors.joining(", ")));
                if (findings.size() > POSITIONS_PER_KIND) {
                    text.append(" (всего ").append(findings.size()).append(')');
                }
                text.append('\n');
            });
        }
        return text.toString();
    }

    private static String javaExecutable() {
        var bin = Path.of(System.getProperty("java.home"), "bin");
        var windows = bin.resolve("java.exe");
        return (Files.isRegularFile(windows) ? windows : bin.resolve("java")).toString();
    }

    private static void removeStaging(Path path, PrintStream err) {
        try (var entries = Files.walk(path)) {
            for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException e) {
            err.println("Trial could not remove its temporary directory: " + path);
        }
    }
}
