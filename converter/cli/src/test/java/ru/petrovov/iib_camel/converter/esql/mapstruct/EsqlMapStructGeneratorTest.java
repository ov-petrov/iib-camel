package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mapstruct.Mapper;
import org.mapstruct.ap.MappingProcessor;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EsqlMapStructGeneratorTest {

    private static final Position AT = new Position(8, 11);
    private static final EsqlMapping.Path INPUT = path(Root.INPUT, "Label");
    private static final EsqlMapping.Path FIRST = path(Root.OUTPUT, "First");
    private static final EsqlMapping.Path SECOND = path(Root.OUTPUT, "Second");
    private static final String LITERAL = "snow: ❄ \"\\u0022\t\n\r\\";
    private static final EsqlMapStructBindings BINDINGS = new EsqlMapStructBindings(
            "example.synthetic", "OrderedMapper", Sample.class.getCanonicalName(), Result.class.getCanonicalName(),
            Map.of(INPUT, "label"), Map.of(FIRST, "first", SECOND, "second"));

    public record Sample(String label) {
    }

    public record Result(String first, String second) {
    }

    @Test
    void generatedMapperPreservesOrderEscapedTextAndUnknownEquality(@TempDir Path temp) throws Exception {
        var program = new Program("Synthetic", List.of(
                new Assign(AT, FIRST, new Read(INPUT)),
                new Branch(AT, new Read(FIRST), new Read(INPUT),
                        List.of(new Assign(AT, SECOND, new Read(FIRST))),
                        List.of(new Assign(AT, SECOND, new Text(LITERAL)))),
                new Assign(AT, FIRST, new Text("after"))));
        var file = Files.writeString(temp.resolve("OrderedMapper.java"),
                EsqlMapStructGenerator.generate(program, BINDINGS));
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(null, null, null)) {
            var classpath = String.join(File.pathSeparator, classpathEntry(Sample.class), classpathEntry(Mapper.class));
            var task = compiler.getTask(null, manager, null,
                    List.of("--release", "21", "-classpath", classpath, "-d", temp.toString()), null,
                    manager.getJavaFileObjects(file));
            task.setProcessors(List.of(new MappingProcessor()));
            assertTrue(task.call());
        }
        try (var loader = new URLClassLoader(new java.net.URL[]{temp.toUri().toURL()}, getClass().getClassLoader())) {
            var type = loader.loadClass("example.synthetic.OrderedMapperImpl");
            var mapper = type.getConstructor().newInstance();
            var map = type.getMethod("map", Sample.class);
            assertEquals(new Result("after", " start "), map.invoke(mapper, new Sample(" start ")));
            assertEquals(new Result("after", LITERAL), map.invoke(mapper, new Sample(null)));
            assertEquals(new Result("after", ""), map.invoke(mapper, new Sample("")));
        }
    }

    @Test
    void rejectsUnknownBindingsEvenOnUnreachableBranch() {
        var unbound = new Read(path(Root.INPUT, "Unknown"));
        var program = new Program("Synthetic", List.of(
                new Branch(new Position(1, 1), new Text("x"), new Text("x"),
                        List.of(new Assign(AT, FIRST, new Text("ok"))),
                        List.of(new Assign(AT, SECOND, unbound)))));
        var error = assertThrows(IllegalArgumentException.class,
                () -> EsqlMapStructGenerator.generate(program, BINDINGS));
        assertTrue(error.getMessage().contains("8:11"));
        assertTrue(error.getMessage().contains("Unknown"));
    }

    private static EsqlMapping.Path path(Root root, String name) {
        return new EsqlMapping.Path(root, List.of(new Segment("", name)));
    }

    private static String classpathEntry(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }
}
