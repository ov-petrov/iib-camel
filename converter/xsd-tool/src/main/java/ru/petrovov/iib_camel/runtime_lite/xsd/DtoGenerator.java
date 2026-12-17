package ru.petrovov.iib_camel.runtime_lite.xsd;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.comments.Comment;
import com.sun.codemodel.JCodeModel;
import com.sun.codemodel.JDefinedClass;
import com.sun.codemodel.JPackage;
import com.sun.codemodel.writer.FileCodeWriter;
import com.sun.tools.xjc.Options;
import com.sun.tools.xjc.Plugin;
import com.sun.tools.xjc.api.ClassNameAllocator;
import com.sun.tools.xjc.api.ErrorListener;
import com.sun.tools.xjc.api.S2JJAXBModel;
import com.sun.tools.xjc.api.XJC;
import com.sun.tools.xjc.outline.Outline;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXParseException;

import javax.lang.model.SourceVersion;
import javax.xml.namespace.QName;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;

final class DtoGenerator {

    void generate(SchemaInputs inputs, String packageName, Path destination, PrintWriter diagnostics) throws IOException {
        generate(inputs, packageName, destination, diagnostics, null, null, null);
    }

    <T> T generate(SchemaInputs inputs, String packageName, Path destination, PrintWriter diagnostics,
                   QName root, String otherRootSimpleName, BiFunction<S2JJAXBModel, Outline, T> inspect)
            throws IOException {
        var binding = bind(inputs, packageName, diagnostics, inspect != null, null);
        if (otherRootSimpleName != null) {
            var mapping = binding.model().get(root);
            var rootClass = mapping == null ? null : mapping.getType().getTypeClass();
            if (rootClass instanceof JDefinedClass dto && dto.outer() == null
                    && otherRootSimpleName.equals(dto.name())) {
                var replacement = nextRootName(dto, binding.outline());
                binding = bind(inputs, packageName, diagnostics, true,
                        (pkg, name) -> pkg.equals(packageName) && name.equals(dto.name()) ? replacement : name);
            }
        }
        T metadata = inspect == null ? null : inspect.apply(binding.model(), binding.outline());
        Files.createDirectory(destination);
        binding.code().build(new FileCodeWriter(destination.toFile(), false, "UTF-8") {
            @Override
            public OutputStream openBinary(JPackage pkg, String fileName) throws IOException {
                if (!pkg.isUnnamed() && !SourceVersion.isName(pkg.name(), SourceVersion.RELEASE_21)) {
                    throw new IOException("Invalid generated Java package: " + pkg.name());
                }
                Path file = Path.of(fileName);
                if (file.isAbsolute() || !fileName.equals(file.getFileName().toString()) || fileName.equals(".")
                    || fileName.equals("..") || fileName.indexOf('\\') >= 0) {
                    throw new IOException("Invalid generated file name: " + fileName);
                }
                Path directory = destination.resolve(pkg.name().replace('.', File.separatorChar));
                Files.createDirectories(directory);
                return Files.newOutputStream(directory.resolve(fileName), StandardOpenOption.CREATE_NEW);
            }
        });
        removeComments(destination);
        return metadata;
    }

    private static String nextRootName(JDefinedClass root, Outline outline) {
        var occupied = new HashSet<String>();
        root._package().classes().forEachRemaining(type -> occupied.add(type.name().toUpperCase(Locale.ROOT)));
        collectNestedNames(root, occupied);
        var occupiedFactoryNames = new HashSet<String>();
        var renamedFactorySuffixes = new HashSet<String>();
        String rootName = root.fullName();
        String nestedPrefix = rootName + ".";
        for (var bean : outline.getPackageContext(root._package()).getClasses()) {
            String className = bean.implClass.fullName();
            String factoryName = bean.target.getSqueezedName();
            if ((className.equals(rootName) || className.startsWith(nestedPrefix))
                    && factoryName.startsWith(root.name())) {
                renamedFactorySuffixes.add(factoryName.substring(root.name().length()));
            } else {
                occupiedFactoryNames.add(factoryName);
            }
        }
        for (int suffix = 2; ; suffix++) {
            String candidate = root.name() + suffix;
            if (!occupied.contains(candidate.toUpperCase(Locale.ROOT))
                    && renamedFactorySuffixes.stream().noneMatch(name -> occupiedFactoryNames.contains(candidate + name))) {
                return candidate;
            }
        }
    }

    private static void collectNestedNames(JDefinedClass owner, Set<String> occupied) {
        owner.classes().forEachRemaining(nested -> {
            occupied.add(nested.name().toUpperCase(Locale.ROOT));
            collectNestedNames(nested, occupied);
        });
    }

    private static Binding bind(SchemaInputs inputs, String packageName, PrintWriter diagnostics, boolean inspect,
                                ClassNameAllocator allocator) {
        var listener = new XjcDiagnostics(diagnostics);
        var compiler = XJC.createSchemaCompiler();
        compiler.setErrorListener(listener);
        compiler.setEntityResolver(inputs.entityResolver());
        compiler.setDefaultPackageName(packageName);
        var capture = new OutlineCapture();
        if (inspect) {
            compiler.forcePackageName(packageName);
            compiler.getOptions().activePlugins.add(capture);
        }
        if (allocator != null) {
            compiler.setClassNameAllocator(allocator);
        }
        compiler.parseSchema(inputs.entrySource());
        var model = compiler.bind();
        if (model == null || listener.hasErrors) {
            throw new IllegalArgumentException("XJC could not bind the schema");
        }
        var code = model.generateCode(null, listener);
        if (listener.hasErrors) {
            throw new IllegalArgumentException("XJC could not generate Java sources");
        }
        return new Binding(model, capture.outline, code);
    }

    private record Binding(S2JJAXBModel model, Outline outline, JCodeModel code) {
    }

    private static final class OutlineCapture extends Plugin {

        private Outline outline;

        @Override
        public String getOptionName() {
            return "Xcapture-dto-outline";
        }

        @Override
        public String getUsage() {
            return getOptionName();
        }

        @Override
        public boolean run(Outline result, Options options, ErrorHandler errors) {
            outline = result;
            return true;
        }
    }

    private void removeComments(Path destination) throws IOException {
        var parser = new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21));
        try (var files = Files.walk(destination)) {
            for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".java")).toList()) {
                var parsed = parser.parse(file);
                if (!parsed.isSuccessful()) {
                    throw new IOException("Cannot parse generated Java source " + destination.relativize(file));
                }
                var unit = parsed.getResult().orElseThrow();
                unit.getAllContainedComments().forEach(Comment::remove);
                Files.writeString(file, unit.toString());
            }
        }
    }

    private static final class XjcDiagnostics implements ErrorListener {

        private final PrintWriter output;
        private boolean hasErrors;

        private XjcDiagnostics(PrintWriter output) {
            this.output = output;
        }

        @Override
        public void error(SAXParseException error) {
            hasErrors = true;
            report(error);
        }

        @Override
        public void fatalError(SAXParseException error) {
            error(error);
        }

        @Override
        public void warning(SAXParseException warning) {
            report(warning);
        }

        @Override
        public void info(SAXParseException info) {
            report(info);
        }

        private void report(SAXParseException diagnostic) {
            output.println("XJC line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage());
        }
    }
}
