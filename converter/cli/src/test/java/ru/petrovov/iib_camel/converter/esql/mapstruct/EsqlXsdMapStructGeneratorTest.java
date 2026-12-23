package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mapstruct.ap.MappingProcessor;

import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Assign;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Branch;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Position;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Program;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Read;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Root;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Segment;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping.Text;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Field;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlXsdMapStructGenerator.Step;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EsqlXsdMapStructGeneratorTest {

    private static final Position AT = new Position(8, 11);
    private static final EsqlMapping.Path INPUT_VALUE = path(Root.INPUT, "Details", "Value");
    private static final EsqlMapping.Path INPUT_MODE = path(Root.INPUT, "Mode");
    private static final EsqlMapping.Path INPUT_REPLACEMENT = path(Root.INPUT, "Replacement");
    private static final EsqlMapping.Path OUTPUT_VALUE = path(Root.OUTPUT, "Group", "Detail", "Value");
    private static final EsqlMapping.Path OUTPUT_SNAPSHOT = path(Root.OUTPUT, "Snapshot");

    private static final Map<EsqlMapping.Path, Field> INPUT = Map.of(
            INPUT_VALUE, field(step("Details", Details.class), step("Value", String.class)),
            INPUT_MODE, field(step("Mode", String.class)),
            INPUT_REPLACEMENT, field(step("Replacement", String.class)));
    private static final Map<EsqlMapping.Path, Field> OUTPUT = Map.of(
            OUTPUT_VALUE, field(step("Group", Group.class), step("Detail", Details.class),
                    step("Value", String.class)),
            OUTPUT_SNAPSHOT, field(step("Snapshot", String.class)));

    public static final class Input {
        private final Details details;
        private final String mode;
        private final String replacement;

        public Input(Details details, String mode, String replacement) {
            this.details = details;
            this.mode = mode;
            this.replacement = replacement;
        }

        public Details getDetails() {
            return details;
        }

        public String getMode() {
            return mode;
        }

        public String getReplacement() {
            return replacement;
        }
    }

    public static final class Output {
        private Group group;
        private String snapshot;

        public Group getGroup() {
            return group;
        }

        public void setGroup(Group group) {
            this.group = group;
        }

        public String getSnapshot() {
            return snapshot;
        }

        public void setSnapshot(String snapshot) {
            this.snapshot = snapshot;
        }
    }

    public static final class Group {
        private Details detail;

        public Details getDetail() {
            return detail;
        }

        public void setDetail(Details detail) {
            this.detail = detail;
        }
    }

    public static final class Details {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    @Test
    void emitsBeanPathsInTheNestedMapperAndQualifiesTheCalculatedProperty() {
        var program = new Program("Synthetic", List.of(
                new Assign(AT, OUTPUT_VALUE, new Read(INPUT_VALUE)),
                new Assign(AT, OUTPUT_SNAPSHOT, new EsqlMapping.Coalesce(List.of(
                        new Read(INPUT_REPLACEMENT), new Read(INPUT_VALUE), new Text(""))))));
        var java = generate(program, OUTPUT);
        assertTrue(java.contains("@BeanMapping(ignoreByDefault = true)"), java);
        assertTrue(java.contains("@Mapping(target = \"group\", source = \"details\", qualifiedByName = \"mapGroup\")"), java);
        assertTrue(java.contains("@Mapping(target = \"detail.value\", source = \"value\")"), java);
        assertTrue(java.contains("@Mapping(target = \"snapshot\", source = \".\", qualifiedByName = \"mapSnapshot\")"), java);
        assertTrue(java.contains("@Named(\"mapSnapshot\")"), java);
    }

    @Test
    void generatedMapStructAppliesOrderedEffectsAndCreatesOnlyPresentContainers(@TempDir Path temp) throws Exception {
        var program = new Program("Synthetic", List.of(
                new Assign(AT, OUTPUT_VALUE, new Read(INPUT_VALUE)),
                new Assign(AT, OUTPUT_SNAPSHOT, new Read(OUTPUT_VALUE)),
                new Branch(AT, new Read(INPUT_MODE), new Text("REPLACE"),
                        List.of(new Assign(AT, OUTPUT_VALUE, new Read(INPUT_REPLACEMENT))), List.of())));
        var file = Files.writeString(temp.resolve("NestedMapper.java"), generate(program, OUTPUT));
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(null, null, null)) {
            var task = compiler.getTask(null, manager, null, List.of("-d", temp.toString()), null,
                    manager.getJavaFileObjects(file));
            task.setProcessors(List.of(new MappingProcessor()));
            assertTrue(task.call());
        }
        try (var loader = new URLClassLoader(new URL[]{temp.toUri().toURL()}, getClass().getClassLoader())) {
            var type = loader.loadClass("example.synthetic.NestedMapperImpl");
            var mapper = type.getConstructor().newInstance();
            var map = type.getMethod("map", Input.class);

            var absent = (Output) map.invoke(mapper, new Input(null, null, null));
            assertNull(absent.getGroup());
            assertNull(absent.getSnapshot());

            var details = new Details();
            details.setValue("  ");
            var cleared = (Output) map.invoke(mapper, new Input(details, "REPLACE", null));
            assertNull(cleared.getGroup());
            assertEquals("  ", cleared.getSnapshot());

            var blank = (Output) map.invoke(mapper, new Input(details, "REPLACE", ""));
            assertEquals("", blank.getGroup().getDetail().getValue());
            assertEquals("  ", blank.getSnapshot());
        }
    }

    @Test
    void rejectsUnboundPathAndConflictingJavaDestination() {
        var unbound = new Program("Synthetic", List.of(new Assign(AT, OUTPUT_VALUE,
                new Read(path(Root.INPUT, "Unknown")))));
        var error = assertThrows(IllegalArgumentException.class, () -> generate(unbound, OUTPUT));
        assertTrue(error.getMessage().contains("8:11"));
        assertTrue(error.getMessage().contains("Unknown"));

        var conflicting = new LinkedHashMap<>(OUTPUT);
        conflicting.put(path(Root.OUTPUT, "Other"), OUTPUT.get(OUTPUT_VALUE));
        var duplicate = assertThrows(IllegalArgumentException.class,
                () -> generate(new Program("Synthetic", List.of()), conflicting));
        assertTrue(duplicate.getMessage().contains("Duplicate output Java member"));
    }

    private static String generate(Program program, Map<EsqlMapping.Path, Field> output) {
        return EsqlXsdMapStructGenerator.generate(program, "example.synthetic", "NestedMapper",
                Input.class.getCanonicalName(), Output.class.getCanonicalName(), INPUT, output);
    }

    private static EsqlMapping.Path path(Root root, String... names) {
        return new EsqlMapping.Path(root, java.util.Arrays.stream(names)
                .map(name -> new Segment("", name)).toList());
    }

    private static Step step(String name, Class<?> type) {
        return new Step("get" + name, "set" + name, type.getCanonicalName(), false);
    }

    private static Field field(Step... steps) {
        return new Field(List.of(steps), false);
    }
}
