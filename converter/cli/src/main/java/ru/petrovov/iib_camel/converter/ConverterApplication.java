package ru.petrovov.iib_camel.converter;

import java.io.PrintStream;
import java.io.PrintWriter;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;
import ru.petrovov.iib_camel.converter.cli.AnalyzeCommand;
import ru.petrovov.iib_camel.converter.cli.ConvertCommand;
import ru.petrovov.iib_camel.converter.cli.EsqlMapStructCommand;

@Command(name = "iib-camel-converter",
         mixinStandardHelpOptions = true,
         version = "iib-camel-converter 0.1.0-SNAPSHOT",
         description = "Миграция IIB → Spring Boot + Apache Camel: one-shot CLI конвертер.")
public final class ConverterApplication implements Runnable {

    @Spec
    private CommandSpec spec;

    @Override
    public void run() {
        var commandLine = spec.commandLine();
        commandLine.usage(commandLine.getOut());
    }

    public static void main(String[] args) {
        var commandLine = commandLine(System.out, System.err);
        System.exit(commandLine.execute(args.length == 0 ? new String[] {"convert"} : args));
    }

    static CommandLine commandLine(PrintStream out, PrintStream err) {
        var commandLine = new CommandLine(new ConverterApplication());
        commandLine.addSubcommand("analyze", new AnalyzeCommand());
        commandLine.addSubcommand("convert", new ConvertCommand());
        commandLine.addSubcommand("esql-mapstruct", new EsqlMapStructCommand());
        commandLine.setOut(new PrintWriter(out, true, out.charset()));
        commandLine.setErr(new PrintWriter(err, true, err.charset()));
        commandLine.setParameterExceptionHandler((exception, arguments) -> {
            exception.getCommandLine().getErr().println("Ошибка аргументов: " + exception.getMessage());
            return 1;
        });
        return commandLine;
    }
}
