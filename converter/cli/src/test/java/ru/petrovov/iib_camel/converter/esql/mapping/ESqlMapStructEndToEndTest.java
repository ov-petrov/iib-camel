package ru.petrovov.iib_camel.converter.esql.mapping;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.Mapper;
import org.mapstruct.ap.MappingProcessor;

import ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.Card;
import ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.Sample;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructBindings;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapStructCompiler;
import ru.petrovov.iib_camel.converter.esql.mapstruct.EsqlMapping;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.SOAP;
import static ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.SOURCE;
import static ru.petrovov.iib_camel.converter.esql.mapping.SoapMappingContractTest.TARGET;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.append;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.assertXml;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.child;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.fixture;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.fixtureText;
import static ru.petrovov.iib_camel.converter.esql.mapping.XmlMappingContract.matches;

public class ESqlMapStructEndToEndTest {

    private static final String GENERATED_PACKAGE = "ru.petrovov.iib_camel.converter.esql.mapping.generated";
    private static final String INDEX_NAMESPACE = "urn:example:index";

    @TempDir
    static Path compilationRoot;

    private static CompiledMapper<Sample, Card> soapMapper;

    public record Swatch(String title, String identifier) {
    }

    public record Index(String kind, String key, String title) {
    }

    @BeforeAll
    static void compileSoapMapper() throws Exception {
        soapMapper = compile(fixtureText("soap/map.esql"), soapBindings(), Sample.class, Card.class);
    }

    @AfterAll
    static void closeSoapMapper() throws Exception {
        if (soapMapper != null) {
            soapMapper.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"day", "night", "absent"})
    void generatedMapperPassesOriginalSoapContract(String scenario) throws Exception {
        SoapMappingContractTest.assertMapsSoapBodyToCard(scenario, soapMapper);
    }

    @Test
    void generatedRoutePassesOriginalNamespaceContract() throws Exception {
        SoapMappingContractTest.assertRejectsWrongNamespace(soapMapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"featured", "standard"})
    void sameCompilerMapsSecondXmlShape(String scenario) throws Exception {
        var bindings = new EsqlMapStructBindings(GENERATED_PACKAGE, "GeneratedPlainMapper" + scenario,
                Swatch.class.getCanonicalName(), Index.class.getCanonicalName(),
                Map.of(input("", "Swatch", "Title"), "title",
                        input("", "Swatch", "Details", "Identifier"), "identifier"),
                Map.of(output(INDEX_NAMESPACE, "Index", "Meta", "Kind"), "kind",
                        output(INDEX_NAMESPACE, "Index", "Meta", "Key"), "key",
                        output(INDEX_NAMESPACE, "Index", "Title"), "title"));

        try (var mapper = compile(fixtureText("plain/map.esql"), bindings, Swatch.class, Index.class)) {
            var input = fixture("plain/" + scenario + "/input.xml");
            var swatch = input.getDocumentElement();
            assertTrue(matches(swatch, "", "Swatch"));
            var details = child(swatch, "", "Details", true);
            var index = mapper.apply(new Swatch(child(swatch, "", "Title", true).getTextContent(),
                    child(details, "", "Identifier", true).getTextContent()));

            var actual = input.getImplementation().createDocument(INDEX_NAMESPACE, "Index", null);
            var root = actual.getDocumentElement();
            var meta = append(root, INDEX_NAMESPACE, "Meta", null);
            append(meta, INDEX_NAMESPACE, "Kind", index.kind());
            append(meta, INDEX_NAMESPACE, "Key", index.key());
            append(root, INDEX_NAMESPACE, "Title", index.title());
            assertXml(fixture("plain/" + scenario + "/expected.xml"), actual);
        }
    }

    @Test
    void rejectsUnboundInputPathInsteadOfGeneratingPartialMapper() throws Exception {
        var esql = fixtureText("soap/map.esql").replace("sample.src:Code", "sample.src:Unbound");
        var error = assertThrows(IllegalArgumentException.class, () -> EsqlMapStructCompiler.compile(esql, soapBindings()));
        assertTrue(error.getMessage().contains("Unbound"), error::getMessage);
    }

    private static EsqlMapStructBindings soapBindings() {
        return new EsqlMapStructBindings(GENERATED_PACKAGE, "GeneratedSoapMapper",
                Sample.class.getCanonicalName(), Card.class.getCanonicalName(),
                Map.of(soapInput("Code"), "code", soapInput("Mode"), "mode", soapInput("Label"), "label"),
                Map.of(output(TARGET, "Card", "Id"), "id", output(TARGET, "Card", "Color"), "color",
                        output(TARGET, "Card", "Caption"), "caption"));
    }

    private static EsqlMapping.Path soapInput(String name) {
        return new EsqlMapping.Path(EsqlMapping.Root.INPUT,
                List.of(new EsqlMapping.Segment(SOAP, "Envelope"), new EsqlMapping.Segment(SOAP, "Body"),
                        new EsqlMapping.Segment(SOURCE, "Sample"), new EsqlMapping.Segment(SOURCE, name)));
    }

    private static EsqlMapping.Path input(String namespace, String... names) {
        return path(EsqlMapping.Root.INPUT, namespace, names);
    }

    private static EsqlMapping.Path output(String namespace, String... names) {
        return path(EsqlMapping.Root.OUTPUT, namespace, names);
    }

    private static EsqlMapping.Path path(EsqlMapping.Root root, String namespace, String[] names) {
        return new EsqlMapping.Path(root, Arrays.stream(names)
                .map(name -> new EsqlMapping.Segment(namespace, name)).toList());
    }

    private static <I, O> CompiledMapper<I, O> compile(String esql, EsqlMapStructBindings bindings,
                                                        Class<I> inputType, Class<O> outputType) throws Exception {
        var source = EsqlMapStructCompiler.compile(esql, bindings);
        var directory = Files.createDirectory(compilationRoot.resolve(bindings.mapperName()));
        var sourceFile = Files.writeString(directory.resolve(bindings.mapperName() + ".java"), source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "These contract tests require a JDK, not a JRE");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var classpath = String.join(File.pathSeparator, classpathEntry(ESqlMapStructEndToEndTest.class),
                classpathEntry(EsqlMapStructCompiler.class), classpathEntry(Mapper.class));
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            var task = compiler.getTask(null, files, diagnostics,
                    List.of("--release", "21", "-classpath", classpath, "-d", directory.toString(), "-s", directory.toString()),
                    null, files.getJavaFileObjects(sourceFile));
            task.setProcessors(List.of(new MappingProcessor()));
            assertTrue(task.call(), () -> diagnostics.getDiagnostics() + System.lineSeparator() + source);
        }

        var loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, inputType.getClassLoader());
        try {
            var implementation = loader.loadClass(bindings.packageName() + "." + bindings.mapperName() + "Impl");
            var mapper = implementation.getConstructor().newInstance();
            return new CompiledMapper<>(loader, mapper, implementation.getMethod("map", inputType), outputType);
        } catch (Exception | LinkageError failure) {
            try {
                loader.close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static String classpathEntry(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private record CompiledMapper<I, O>(URLClassLoader loader, Object mapper, Method method,
                                        Class<O> outputType) implements Function<I, O>, AutoCloseable {

        @Override
        public O apply(I input) {
            try {
                return outputType.cast(method.invoke(mapper, input));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Could not run freshly compiled MapStruct mapper", e);
            }
        }

        @Override
        public void close() throws Exception {
            loader.close();
        }
    }
}
