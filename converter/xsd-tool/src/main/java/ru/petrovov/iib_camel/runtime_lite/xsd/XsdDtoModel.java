package ru.petrovov.iib_camel.runtime_lite.xsd;

import com.sun.codemodel.JClass;
import com.sun.codemodel.JMod;
import com.sun.tools.xjc.api.S2JJAXBModel;
import com.sun.tools.xjc.model.CElementPropertyInfo;
import com.sun.tools.xjc.outline.ClassOutline;
import com.sun.tools.xjc.outline.FieldOutline;
import com.sun.tools.xjc.outline.Outline;
import com.sun.xml.xsom.XSComplexType;
import com.sun.xml.xsom.XSElementDecl;
import com.sun.xml.xsom.XSModelGroup;
import com.sun.xml.xsom.XSParticle;
import com.sun.xml.xsom.XSType;

import javax.lang.model.SourceVersion;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class XsdDtoModel {

    private static final QName STRING = new QName(XMLConstants.W3C_XML_SCHEMA_NS_URI, "string");
    private static final QName ANY_TYPE = new QName(XMLConstants.W3C_XML_SCHEMA_NS_URI, "anyType");
    private static final String JAVA_STRING = "java.lang.String";
    private static final Set<String> DRAFT_SCALARS = Set.of(JAVA_STRING, "java.math.BigDecimal", "java.math.BigInteger",
            "int", "long", "short", "byte", "boolean", "double", "float", "java.lang.Integer", "java.lang.Long",
            "java.lang.Short", "java.lang.Byte", "java.lang.Boolean", "java.lang.Double", "java.lang.Float");
    private static final int MAX_SCHEMA_DEPTH = 64;

    private XsdDtoModel() {
    }

    public static Model generate(Path schema, QName preferredRoot, String packageName, Path destination,
                                 PrintWriter diagnostics) throws Exception {
        return generate(schema, preferredRoot, packageName, destination, diagnostics, false);
    }

    public static Model generate(Path schema, QName preferredRoot, String packageName, Path destination,
                                 PrintWriter diagnostics, boolean allowCollections) throws Exception {
        return generate(schema, preferredRoot, packageName, destination, diagnostics, allowCollections, null);
    }

    public static Model generate(Path schema, QName preferredRoot, String packageName, Path destination,
                                 PrintWriter diagnostics, boolean allowCollections, Model source) throws Exception {
        return generate(schema, preferredRoot, packageName, destination, diagnostics, allowCollections, false, source);
    }

    public static Model generateDraft(Path schema, QName preferredRoot, String packageName, Path destination,
                                      PrintWriter diagnostics) throws Exception {
        return generateDraft(schema, preferredRoot, packageName, destination, diagnostics, null);
    }

    public static Model generateDraft(Path schema, QName preferredRoot, String packageName, Path destination,
                                      PrintWriter diagnostics, Model source) throws Exception {
        return generate(schema, preferredRoot, packageName, destination, diagnostics, true, true, source);
    }

    private static Model generate(Path schema, QName preferredRoot, String packageName, Path destination,
                                  PrintWriter diagnostics, boolean allowCollections, boolean draft, Model source)
            throws Exception {
        Objects.requireNonNull(diagnostics, "diagnostics");
        if (packageName == null || !SourceVersion.isName(packageName, SourceVersion.RELEASE_21)) {
            throw new IllegalArgumentException("Expected a valid Java package name");
        }
        var inputs = SchemaInputs.load(schema);
        QName root = selectRoot(inputs.roots(), preferredRoot);
        String otherRootSimpleName = source == null ? null
                : source.javaType().substring(source.javaType().lastIndexOf('.') + 1);
        return new DtoGenerator().generate(inputs, packageName, destination, diagnostics, root, otherRootSimpleName,
                (binding, outline) -> inspect(binding, outline, root, allowCollections, draft));
    }

    private static QName selectRoot(Set<QName> entryRoots, QName preferred) {
        if (preferred != null) {
            if (!entryRoots.contains(preferred)) {
                throw new IllegalArgumentException("No entry schema element for root " + preferred);
            }
            return preferred;
        }
        if (entryRoots.size() != 1) {
            throw new IllegalArgumentException("Expected one entry schema root or an explicit QName; found " + entryRoots);
        }
        return entryRoots.iterator().next();
    }

    private static Model inspect(S2JJAXBModel model, Outline outline, QName root, boolean allowCollections,
                                 boolean draft) {
        if (outline == null || outline.getModel().schemaComponent == null) {
            throw new IllegalArgumentException("XJC did not expose its schema binding outline");
        }
        var rootPath = List.of(root);
        var mapping = model.get(root);
        if (mapping == null) {
            throw error(rootPath, "XJC did not bind the selected root");
        }
        var element = outline.getModel().schemaComponent.getElementDecl(root.getNamespaceURI(), root.getLocalPart());
        if (element == null) {
            throw error(rootPath, "XJC did not expose the selected schema declaration");
        }
        if (!draft) {
            validateElement(element, rootPath);
        }
        var type = mapping.getType().getTypeClass().fullName();
        var inspector = new Inspector(outline, allowCollections, draft);
        if (draft) {
            var rootBean = inspector.classes.get(type);
            if (rootBean == null || (rootBean.implClass.mods().getValue() & JMod.ABSTRACT) != 0) {
                throw error(rootPath, "draft requires a concrete root DTO");
            }
        }
        inspector.walk(element.getType(), type, rootPath, List.of(), new HashSet<>());
        return new Model(root, type, inspector.fields, inspector.nodes);
    }

    private static final class Inspector {

        private final Map<String, ClassOutline> classes = new HashMap<>();
        private final Map<List<QName>, Field> fields = new LinkedHashMap<>();
        private final Map<List<QName>, Node> nodes = new LinkedHashMap<>();
        private final boolean allowCollections;
        private final boolean draft;

        Inspector(Outline outline, boolean allowCollections, boolean draft) {
            this.allowCollections = allowCollections;
            this.draft = draft;
            for (ClassOutline bean : outline.getClasses()) {
                classes.put(bean.implClass.fullName(), bean);
            }
        }

        void walk(XSType type, String javaType, List<QName> path, List<NodeStep> steps, Set<String> ancestors) {
            if (path.size() > MAX_SCHEMA_DEPTH) {
                throw error(path, "schema nesting depth exceeds " + MAX_SCHEMA_DEPTH);
            }
            if (!ancestors.add(javaType)) {
                throw error(path, "recursive DTO types are outside the mapping profile");
            }
            try {
                inspectChildren(type, javaType, path, steps, ancestors);
            } catch (IllegalArgumentException e) {
                if (!draft) {
                    throw e;
                }
            } finally {
                ancestors.remove(javaType);
            }
        }

        private void inspectChildren(XSType type, String javaType, List<QName> path, List<NodeStep> steps,
                                     Set<String> ancestors) {
            if (draft) {
                inspectDraftChildren(javaType, path, steps, ancestors);
                return;
            }
            var complex = type.asComplexType();
            if (complex == null || complex.isMixed() || complex.isAbstract()
                    || !isNamedType(complex.getBaseType(), ANY_TYPE) || !complex.getSubtypes().isEmpty()
                    || complex.getRedefinedBy() != null || !complex.getAttributeUses().isEmpty()
                    || complex.getAttributeWildcard() != null) {
                throw error(path, "expected a concrete, non-derived sequence without mixed content or attributes");
            }
            var sequence = sequence(complex, path);
            var bean = classes.get(javaType);
            if (bean == null || (bean.implClass.mods().getValue() & JMod.ABSTRACT) != 0
                    || !"java.lang.Object".equals(bean.implClass._extends().fullName())) {
                throw error(path, "expected a concrete XJC bean; found " + javaType);
            }
            var declaredFields = boundFields(bean, path);
            var seen = new HashSet<QName>();
            for (var particle : sequence.getChildren()) {
                inspectElement(particle, path, steps, ancestors, bean, declaredFields, seen);
            }
            if (seen.size() != declaredFields.size()) {
                throw error(path, "the generated bean contains additional properties outside the mapping profile");
            }
        }

        private void inspectDraftChildren(String javaType, List<QName> path, List<NodeStep> steps,
                                          Set<String> ancestors) {
            var bean = classes.get(javaType);
            if (bean == null || (bean.implClass.mods().getValue() & JMod.ABSTRACT) != 0) {
                return;
            }
            var seen = new HashSet<QName>();
            for (var owner = bean; owner != null; owner = owner.getSuperClass()) {
                var declared = boundFields(owner, path);
                for (var field : declared.values()) {
                    if (field.getPropertyInfo().getSchemaComponent() instanceof XSParticle particle) {
                        try {
                            inspectElement(particle, path, steps, ancestors, owner, declared, seen);
                        } catch (IllegalArgumentException ignored) {
                            continue;
                        }
                    }
                }
            }
        }

        private void inspectElement(XSParticle particle, List<QName> path, List<NodeStep> steps,
                                    Set<String> ancestors, ClassOutline bean, Map<QName, FieldOutline> declaredFields,
                                    Set<QName> seen) {
            var child = particle.getTerm().asElementDecl();
            if (child == null) {
                throw error(path, "only direct element children of xs:sequence are supported");
            }
            QName childName = new QName(child.getTargetNamespace(), child.getName());
            List<QName> childPath = append(path, childName);
            int minOccurs = occurs(particle.getMinOccurs(), childPath);
            int maxOccurs = occurs(particle.getMaxOccurs(), childPath);
            validateOccurs(minOccurs, maxOccurs, childPath);
            if (!seen.add(childName)) {
                if (draft) {
                    fields.keySet().removeIf(qNames -> qNames.size() >= childPath.size()
                            && qNames.subList(0, childPath.size()).equals(childPath));
                }
                throw error(childPath, "duplicate element paths are ambiguous");
            }
            validateElement(child, childPath);
            FieldOutline field = declaredFields.get(childName);
            if (field == null) {
                throw error(childPath, "no ordinary XJC bean property for this QName");
            }
            NodeStep step = accessors(bean, field, minOccurs, maxOccurs, childPath);
            var childSteps = append(steps, step);
            nodes.put(childPath, new Node(childSteps));
            if (child.getType().isSimpleType() && (draft ? DRAFT_SCALARS.contains(step.javaType())
                    : isNamedType(child.getType(), STRING))) {
                if (!draft && !JAVA_STRING.equals(step.javaType())) {
                    throw error(childPath, "xs:string does not bind to java.lang.String");
                }
                if (childSteps.stream().noneMatch(NodeStep::collection)) {
                    var scalarSteps = childSteps.stream().map(NodeStep::scalarStep).toList();
                    fields.put(childPath, new Field(scalarSteps, scalarSteps.stream().allMatch(Step::required)));
                }
            } else if (child.getType().isComplexType()) {
                walk(child.getType(), step.javaType(), childPath, childSteps, ancestors);
            } else {
                throw error(childPath, "only plain xs:string leaves are supported");
            }
        }

        private void validateOccurs(int min, int max, List<QName> path) {
            if (!allowCollections && (max != 1 || min < 0 || min > 1)) {
                throw error(path, "expected a singleton element (minOccurs 0/1, maxOccurs 1)");
            }
            if (min < 0 || (max != XSParticle.UNBOUNDED && (max < 1 || min > max))) {
                throw error(path, "unsupported minOccurs/maxOccurs range");
            }
        }

        private static int occurs(BigInteger count, List<QName> path) {
            try {
                return count.intValueExact();
            } catch (ArithmeticException tooLarge) {
                throw error(path, "occurrence bound is outside the Java int range");
            }
        }

        private Map<QName, FieldOutline> boundFields(ClassOutline bean, List<QName> path) {
            Map<QName, FieldOutline> byElement = new HashMap<>();
            var ambiguous = new HashSet<QName>();
            for (var field : bean.getDeclaredFields()) {
                if (!(field.getPropertyInfo() instanceof CElementPropertyInfo property)
                        || property.getTypes().size() != 1 || (!allowCollections && property.isCollection())
                        || property.getAdapter() != null
                        || property.isValueList()) {
                    if (draft) {
                        continue;
                    }
                    throw error(path, allowCollections ? "expected an ordinary XJC element property"
                            : "expected an ordinary singleton XJC element property");
                }
                var name = property.getTypes().getFirst().getTagName();
                if (byElement.putIfAbsent(name, field) != null) {
                    if (draft) {
                        ambiguous.add(name);
                    } else {
                        throw error(append(path, name), "more than one XJC property binds this QName");
                    }
                }
            }
            ambiguous.forEach(byElement::remove);
            return byElement;
        }

        private static NodeStep accessors(ClassOutline bean, FieldOutline field, int min, int max, List<QName> path) {
            boolean collection = max != 1;
            if (field.getPropertyInfo().isCollection() != collection) {
                throw error(path, "XJC property cardinality does not match the XSD");
            }
            String suffix = field.getPropertyInfo().getName(true);
            var rawType = field.getRawType();
            String accessorType = rawType.fullName();
            var getter = bean.implClass.methods().stream().filter(method ->
                    (method.name().equals("get" + suffix) || (("boolean".equals(accessorType)
                            || "java.lang.Boolean".equals(accessorType)) && method.name().equals("is" + suffix)))
                            && method.params().isEmpty()
                            && method.type().fullName().equals(accessorType)
                            && (method.mods().getValue() & JMod.PUBLIC) != 0).findFirst();
            var setter = bean.implClass.methods().stream().filter(method ->
                    method.name().equals("set" + suffix) && method.params().size() == 1
                            && method.params().getFirst().type().fullName().equals(accessorType)
                            && "void".equals(method.type().fullName())
                            && (method.mods().getValue() & JMod.PUBLIC) != 0).findFirst();
            if (collection) {
                if (!(rawType instanceof JClass list) || !List.class.getName().equals(list.erasure().fullName())
                        || list.getTypeParameters().size() != 1 || getter.isEmpty() || setter.isPresent()) {
                    throw error(path, "expected a public JAXB live List getter without a setter");
                }
                return new NodeStep(getter.orElseThrow().name(), null,
                        list.getTypeParameters().getFirst().fullName(), min, max);
            }
            if (getter.isEmpty() || setter.isEmpty()) {
                throw error(path, "the XJC property does not have matching public getter and setter");
            }
            return new NodeStep(getter.orElseThrow().name(), setter.orElseThrow().name(), accessorType, min, max);
        }
    }

    private static XSModelGroup sequence(XSComplexType type, List<QName> path) {
        var particle = type.getContentType().asParticle();
        if (particle == null || !BigInteger.ONE.equals(particle.getMinOccurs())
                || !BigInteger.ONE.equals(particle.getMaxOccurs())) {
            throw error(path, "expected one xs:sequence particle");
        }
        var group = particle.getTerm().asModelGroup();
        if (group == null || group.getCompositor() != XSModelGroup.SEQUENCE || group.getChildren().length == 0) {
            throw error(path, "only non-empty xs:sequence content is supported");
        }
        return group;
    }

    private static void validateElement(XSElementDecl element, List<QName> path) {
        if (element.isNillable() || element.isAbstract() || element.getDefaultValue() != null
                || element.getFixedValue() != null || element.getSubstAffiliation() != null
                || (element.isGlobal() && element.getSubstitutables().size() > 1)
                || !element.getIdentityConstraints().isEmpty()) {
            throw error(path, "nillable, abstract, defaulted, fixed, substitutable, or constrained elements are unsupported");
        }
    }

    private static boolean isNamedType(XSType type, QName name) {
        return name.getNamespaceURI().equals(type.getTargetNamespace()) && name.getLocalPart().equals(type.getName());
    }

    private static IllegalArgumentException error(List<QName> path, String reason) {
        return new IllegalArgumentException("XSD path " + path + ": " + reason);
    }

    private static <T> List<T> append(List<T> old, T item) {
        List<T> copy = new ArrayList<>(old);
        copy.add(item);
        return List.copyOf(copy);
    }

    public record Model(QName root, String javaType, Map<List<QName>, Field> fields, Map<List<QName>, Node> nodes) {

        public Model {
            fields = copyPaths(fields);
            nodes = copyPaths(nodes);
        }

        public Model(QName root, String javaType, Map<List<QName>, Field> fields) {
            this(root, javaType, fields, Map.of());
        }

        private static <T> Map<List<QName>, T> copyPaths(Map<List<QName>, T> paths) {
            Map<List<QName>, T> copy = new LinkedHashMap<>();
            paths.forEach((key, value) -> copy.put(List.copyOf(key), value));
            return Collections.unmodifiableMap(copy);
        }
    }

    public record Node(List<NodeStep> steps) {

        public Node {
            steps = List.copyOf(steps);
        }
    }

    public record NodeStep(String getter, String setter, String javaType, int minOccurs, int maxOccurs) {

        public boolean collection() {
            return maxOccurs != 1;
        }

        private Step scalarStep() {
            return new Step(getter, setter, javaType, minOccurs == 1);
        }
    }

    public record Field(List<Step> steps, boolean required) {

        public Field {
            steps = List.copyOf(steps);
        }
    }

    public record Step(String getter, String setter, String javaType, boolean required) {
    }
}
