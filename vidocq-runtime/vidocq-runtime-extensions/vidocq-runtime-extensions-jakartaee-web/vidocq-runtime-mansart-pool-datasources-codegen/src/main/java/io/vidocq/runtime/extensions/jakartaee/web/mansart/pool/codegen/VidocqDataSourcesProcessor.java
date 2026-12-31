/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.codegen;

import io.vidocq.runtime.spi.resource.ResourceDefinition;
import io.vidocq.runtime.spi.resource.ResourceDefinitionFile;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Filer;
import javax.annotation.processing.Messager;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * APT processor that generates one {@code @Named @Singleton} {@link javax.sql.DataSource} holder per
 * declared named datasource, so {@code @Inject @Named("X") DataSource} and
 * {@code @Repository(dataStore="X")} resolve at runtime to the pool registered under that name in
 * {@code NamedDataSourceRegistry}.
 *
 * <p>Datasource names are discovered from four build-visible sources, merged and deduplicated:
 * <ol>
 *   <li>the {@code @VidocqDataSources({...})} annotation (always build-visible);</li>
 *   <li>{@code vidocq.pool.<name>.url} keys parsed from the static {@code vidocq.properties} /
 *       {@code application.properties} on the build output (the Vidocq config convention).</li>
 *   <li>the {@code @DataSourceDefinition}s of the compiled classes, written as a {@link ResourceDefinitionFile}
 *       of type {@code datasource} for the pool extension ({@link DefinitionReader}).</li>
 *   <li>the {@code <data-source>}s of the web descriptors on the build output ({@link DescriptorReader}), when the
 *       compilation sees the extension that opens their pools.</li>
 * </ol>
 *
 * <p>Generation follows the Quarkus split: the <em>structure</em> (which datasources exist) is fixed
 * at build time so the beans are AOT-safe; the <em>values</em> (url/credentials) stay runtime via
 * MicroProfile Config. The generated holder is a plain Java source emitted through {@code Filer} —
 * no bytecode manipulation. Holders are emitted in the package of the {@code @VidocqDataSources}
 * anchor element, each carrying {@code @Named("X")} plus the {@code @ManagedDataSource} marker
 * qualifier (so a named datasource never pollutes the unqualified {@code @Default} resolution). The names
 * are also listed in {@code META-INF/vidocq/datasources.list}, for the pool extension.
 *
 * <p>A module whose names are all in its properties needs no annotation: the compilation of its
 * {@code module-info.java} anchors them, in the first package of the module. A compilation without a
 * module declaration (the tests compiled into the module, a classpath build) takes the names of the
 * properties only alongside the annotation, so the tests of a module never generate a second bean per
 * name.
 */
// Every annotation, none included: javac runs a processor only when the sources carry an annotation it supports, and
// a module whose pools are all in its vidocq.properties carries no @VidocqDataSources (BUG-20261113-01). The
// processor claims nothing.
@SupportedAnnotationTypes("*")
@SupportedSourceVersion(SourceVersion.RELEASE_25)
public final class VidocqDataSourcesProcessor extends AbstractProcessor {

    private static final String ANNOTATION =
            "io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.VidocqDataSources";
    private static final String BASE_HOLDER =
            "io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.AbstractNamedDataSourceHolder";
    private static final String MARKER_QUALIFIER =
            "io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.ManagedDataSource";

    private static final String EXTENSION_MODULE = "io.vidocq.runtime.extensions.jakartaee.web.mansart.pool";

    /** A class of the extension that opens the pools of the web descriptors, found by its name: no module requires it. */
    private static final String WEB_XML_POOLS =
            "io.vidocq.runtime.extensions.jakartaee.web.mansart.pool.webxml.WebXmlPools";

    private static final String POOL_PREFIX = "vidocq.pool.";
    private static final String URL_SUFFIX  = ".url";
    /** Read by {@code DeclaredDataSources} of the pool extension. */
    private static final String NAMES_LIST = "META-INF/vidocq/datasources.list";
    /** Read by the pool extension: the values of each {@code @DataSourceDefinition}. */
    private static final String DEFINITIONS = ResourceDefinitionFile.path("datasource");
    /** Read by {@code BuiltLinks} of the naming extension: the names of the definitions outside java:comp/env. */
    private static final String LINKS = "META-INF/vidocq/jndi-links.properties";
    private static final List<String> CONFIG_FILES = List.of("vidocq.properties", "application.properties");

    private Filer filer;
    private Messager messager;
    private Elements elements;
    private boolean generated;
    /** Whether this compilation is of the whole module: the module declaration is among its sources. */
    private boolean moduleCompiled;
    /** The lists this compilation wrote. */
    private final Set<String> written = new HashSet<>();

    @Override
    public synchronized void init(ProcessingEnvironment env) {
        super.init(env);
        this.filer = env.getFiler();
        this.messager = env.getMessager();
        this.elements = env.getElementUtils();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (roundEnv.processingOver()) {
            emptyWhatIsGone();
            return false;
        }
        if (generated) {
            return false;
        }
        moduleCompiled |= declaredModule(roundEnv) != null;
        Collection<DefinitionReader.Definition> definitions = new DefinitionReader(elements, messager).read(roundEnv);
        TypeElement annType = poolExtension(roundEnv, definitions);
        if (annType == null) {
            definitions.forEach(this::withoutTheExtension);
            return false;
        }
        Set<? extends Element> anchors = roundEnv.getElementsAnnotatedWith(annType);
        Set<String> names = new TreeSet<>();
        for (Element e : anchors) {
            names.addAll(readAnnotationNames(e));
        }
        definitions.forEach(definition -> names.add(definition.pool()));

        Element anchor = anchors.isEmpty() ? declaredModule(roundEnv) : anchorOf(anchors);
        if (anchor != null) {
            names.addAll(readConfigNames());
            names.addAll(descriptorNames(names, anchor));
        } else if (!definitions.isEmpty()) {
            // The definitions of a compilation without a module: the names of the properties are not its own.
            anchor = definitions.iterator().next().origin();
        }
        if (anchor == null || (names.isEmpty() && anchors.isEmpty())) {
            return false;
        }
        generated = true;
        String targetPackage = packageFor(anchor);
        if (targetPackage == null) {
            if (!anchors.isEmpty()) {
                messager.printMessage(Diagnostic.Kind.ERROR,
                        "@VidocqDataSources on module " + anchor + " needs a package to hold the generated "
                                + "datasource beans, and the module declares none: annotate a class or a package instead",
                        anchor);
            }
            return false;
        }
        Set<String> classNames = new HashSet<>();
        for (String name : names) {
            generateHolder(targetPackage, name, classNames, anchor);
        }
        writeNames(names, anchor);
        writeDefinitions(definitions, anchor);
        return false;
    }

    /**
     * The annotation of the pool extension, as the compiled module sees it, or {@code null}: a module of the graph
     * this one does not read is of no use to the generated holders.
     */
    private TypeElement poolExtension(RoundEnvironment round, Collection<DefinitionReader.Definition> definitions) {
        Element compiled = declaredModule(round);
        if (compiled == null && !definitions.isEmpty()) {
            compiled = elements.getModuleOf(definitions.iterator().next().origin());
        }
        return compiled instanceof ModuleElement module ? elements.getTypeElement(module, ANNOTATION)
                : elements.getTypeElement(ANNOTATION);
    }

    /**
     * The pools of the {@code <data-source>}s this module's web descriptors declare. Without the extension that reads
     * them at start, each one no other source names is a warning: its holder would only fail on first use. A name in no
     * namespace is left to the start, which refuses it.
     */
    private Set<String> descriptorNames(Set<String> others, Element anchor) {
        boolean opened = elements.getTypeElement(WEB_XML_POOLS) != null;
        Set<String> pools = new TreeSet<>();
        for (String declared : new DescriptorReader(filer, messager).dataSources()) {
            String name = DefinitionReader.absolute(declared);
            String pool = DefinitionReader.pool(name);
            if (opened && !pool.isBlank()) {
                pools.add(pool);
            } else if (!opened && !others.contains(pool)) {
                messager.printMessage(Diagnostic.Kind.WARNING, "The <data-source> " + name + " of the web descriptors"
                        + " opens no pool: depend on vidocq-runtime-mansart-pool-webxml-extension,"
                        + " and add it to the module graph when no build tool does", anchor);
            }
        }
        return pools;
    }

    /** Nothing opens the pool of a definition when the compilation does not see the pool extension. */
    private void withoutTheExtension(DefinitionReader.Definition definition) {
        messager.printMessage(Diagnostic.Kind.WARNING, "@DataSourceDefinition " + definition.name()
                + " opens no pool: this compilation does not see the pool extension. Depend on"
                + " vidocq-runtime-mansart-pool-extension, and add \"requires " + EXTENSION_MODULE
                + "\" to module-info.java", definition.origin());
    }

    /**
     * Empties each list an earlier compilation of this module wrote and this one does not: a definition that is gone
     * would still open its pool, and leave its password in the application. A compilation without the module
     * declaration may be of a few classes, and empties nothing. Not a deletion: javac's {@code Filer} refuses one.
     */
    private void emptyWhatIsGone() {
        if (moduleCompiled) {
            if (!written.contains(DEFINITIONS)) {
                emptyDefinitions();
            }
            if (!written.contains(LINKS)) {
                empty(LINKS);
            }
        }
    }

    /**
     * Empties the resource definitions file: {@code end=0}, so no definition is left to open a pool. A file an
     * interrupted build left at 0 byte is emptied too, since the reader refuses it; only a missing file is left
     * alone.
     */
    private void emptyDefinitions() {
        try (InputStream in = filer.getResource(StandardLocation.CLASS_OUTPUT, "", DEFINITIONS).openInputStream()) {
            in.read(); // the file exists, even at 0 byte: empty it. Only a missing file is left alone.
        } catch (IOException _) {
            return; // no earlier compilation wrote it
        }
        write(DEFINITIONS, ResourceDefinitionFile.write(List.of()));
    }

    private void empty(String name) {
        try (InputStream in = filer.getResource(StandardLocation.CLASS_OUTPUT, "", name).openInputStream()) {
            if (in.read() < 0) {
                return;
            }
        } catch (IOException _) {
            return; // no earlier compilation wrote it
        }
        write(name, "");
    }

    /** The definitions as resource definitions, for the pool extension, and the names it leaves to a naming service. */
    private void writeDefinitions(Collection<DefinitionReader.Definition> definitions, Element origin) {
        List<ResourceDefinition> resourceDefinitions = new ArrayList<>();
        Map<String, String> links = new TreeMap<>();
        for (DefinitionReader.Definition definition : definitions) {
            resourceDefinitions.add(new ResourceDefinition("datasource", definition.name(), "@DataSourceDefinition",
                    definition.values(), definition.properties()));
            if (definition.needsLink()) {
                links.put(definition.name(), definition.poolName());
            }
        }
        if (!resourceDefinitions.isEmpty()) {
            written.add(DEFINITIONS);
            write(DEFINITIONS, ResourceDefinitionFile.write(resourceDefinitions), origin);
        }
        writeProperties(LINKS, links, origin);
    }

    /** Written by hand: {@code Properties.store} dates the file, and the same sources must give the same bytes. */
    private void writeProperties(String name, Map<String, String> values, Element origin) {
        if (values.isEmpty()) {
            return;
        }
        written.add(name);
        write(name, values.entrySet().stream()
                .map(value -> escaped(value.getKey()) + "=" + escaped(value.getValue()) + "\n")
                .collect(Collectors.joining()), origin);
    }

    private void write(String name, String content, Element... origin) {
        try {
            FileObject file = filer.createResource(StandardLocation.CLASS_OUTPUT, "", name, origin);
            try (Writer out = file.openWriter()) {
                out.write(content);
            }
        } catch (IOException e) {
            messager.printMessage(Diagnostic.Kind.ERROR, "Failed to write " + name + ": " + e.getMessage());
        }
    }

    /** As {@code Properties} reads it, in ASCII: every other character than a letter, a digit or {@code . / _ -}. */
    private static String escaped(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 128 && Character.isLetterOrDigit(c)) || "./_-".indexOf(c) >= 0) {
                out.append(c);
            } else {
                out.append("\\u").append(HexFormat.of().toHexDigits(c));
            }
        }
        return out.toString();
    }

    /**
     * Lists the names for the pool extension, which opens the pool of each name the configuration of the process has a
     * URL for: it cannot tell a name from an environment variable, {@code VIDOCQ_POOL_AUDIT_URL} (BUG-20261204-53).
     */
    private void writeNames(Set<String> names, Element origin) {
        if (names.isEmpty()) {
            return;
        }
        try {
            FileObject list = filer.createResource(StandardLocation.CLASS_OUTPUT, "", NAMES_LIST, origin);
            try (PrintWriter pw = new PrintWriter(list.openWriter())) {
                names.forEach(pw::println);
            }
        } catch (IOException e) {
            messager.printMessage(Diagnostic.Kind.ERROR, "Failed to write " + NAMES_LIST + ": " + e.getMessage());
        }
    }

    /**
     * Holders are emitted in the package of the first annotated type or package; a module declaration has no package
     * of its own, so it only anchors when nothing else does.
     */
    private static Element anchorOf(Set<? extends Element> anchors) {
        for (Element candidate : anchors) {
            if (candidate.getKind() != ElementKind.MODULE) {
                return candidate;
            }
        }
        return anchors.iterator().next();
    }

    /**
     * Without the annotation, the module declaration this compilation compiles anchors the names of the properties.
     * A compilation without one, the tests compiled into a module or a classpath build, generates nothing: its
     * holders would be second beans of the names its module already serves.
     */
    private static Element declaredModule(RoundEnvironment roundEnv) {
        for (Element root : roundEnv.getRootElements()) {
            if (root instanceof ModuleElement module && !module.isUnnamed()) {
                return module;
            }
        }
        return null;
    }

    /**
     * The package that receives the holders: the one enclosing a type or package anchor, and for a
     * module declaration (which has no package) the first package of the module, in name order.
     * Returns {@code null} when the module has no package.
     */
    private String packageFor(Element anchor) {
        if (anchor instanceof ModuleElement module) {
            return module.getEnclosedElements().stream()
                    .filter(PackageElement.class::isInstance)
                    .map(e -> ((PackageElement) e).getQualifiedName().toString())
                    .filter(name -> !name.isEmpty())
                    .sorted()
                    .findFirst()
                    .orElse(null);
        }
        return elements.getPackageOf(anchor).getQualifiedName().toString();
    }

    /** Reads the {@code value()} array of {@code @VidocqDataSources} via the annotation mirror. */
    private List<String> readAnnotationNames(Element element) {
        for (AnnotationMirror am : element.getAnnotationMirrors()) {
            if (!am.getAnnotationType().toString().equals(ANNOTATION)) {
                continue;
            }
            for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
                    : am.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("value")) {
                    return extractStringArray(entry.getValue());
                }
            }
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private List<String> extractStringArray(AnnotationValue value) {
        Object raw = value.getValue();
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return ((List<? extends AnnotationValue>) list).stream()
                .map(av -> String.valueOf(av.getValue()))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /**
     * Parses {@code vidocq.pool.<name>.url} keys from the build-visible config files. Absent files
     * are silently ignored — the annotation remains the robust path.
     */
    private Set<String> readConfigNames() {
        Set<String> names = new TreeSet<>();
        for (String file : CONFIG_FILES) {
            try {
                FileObject fo = filer.getResource(StandardLocation.CLASS_OUTPUT, "", file);
                Properties props = new Properties();
                try (InputStream in = fo.openInputStream()) {
                    props.load(new StringReader(text(in.readAllBytes())));
                }
                for (String key : props.stringPropertyNames()) {
                    String name = namedDatasourceOf(key);
                    if (name != null) {
                        names.add(name);
                    }
                }
            } catch (IOException | IllegalArgumentException _) {
                // file absent or unreadable at this build phase — annotation still covers it
            }
        }
        return names;
    }

    /**
     * The text of a configuration file, decoded as the runtime decodes it at start: UTF-8, else ISO-8859-1 when the
     * bytes are not valid UTF-8, a UTF-8 byte order mark at the start dropped (BUG-20261209-140). A processor depends
     * on no runtime module, so it decodes the file itself.
     */
    private static String text(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException _) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * Returns the datasource name for a {@code vidocq.pool.<name>.url} key, or {@code null} for the
     * default ({@code vidocq.pool.url}) or any non-matching key. Only single-segment names match.
     */
    private static String namedDatasourceOf(String key) {
        if (key.length() <= POOL_PREFIX.length() + URL_SUFFIX.length()
                || !key.startsWith(POOL_PREFIX) || !key.endsWith(URL_SUFFIX)) {
            return null;
        }
        String name = key.substring(POOL_PREFIX.length(), key.length() - URL_SUFFIX.length());
        return name.indexOf('.') < 0 ? name : null;
    }

    private void generateHolder(String pkg, String name, Set<String> taken, Element origin) {
        String base = "_" + sanitize(name);
        String className = base + "$DataSource";
        for (int other = 2; !taken.add(className); other++) { // jdbc/orders and jdbc_orders
            className = base + "_" + other + "$DataSource";
        }
        String fqcn = pkg.isEmpty() ? className : pkg + "." + className;
        try {
            JavaFileObject jfo = filer.createSourceFile(fqcn, origin);
            try (PrintWriter pw = new PrintWriter(jfo.openWriter())) {
                if (!pkg.isEmpty()) {
                    pw.println("package " + pkg + ";");
                    pw.println();
                }
                pw.println("import jakarta.inject.Named;");
                pw.println("import jakarta.inject.Singleton;");
                pw.println();
                pw.println("/** Generated by " + getClass().getName() + " — do not edit. */");
                pw.println("@Named(" + elements.getConstantExpression(name) + ")");
                // Marker qualifier: keeps this @Named holder out of the @Default candidate set, so an
                // unqualified @Inject DataSource still resolves to the @Default pool alone.
                pw.println("@" + MARKER_QUALIFIER);
                pw.println("@Singleton");
                // Declare DataSource as a DIRECT interface (the impls are inherited from BASE_HOLDER):
                // the Vauban indexer reads a bean's types from its own source element and does not walk
                // the interfaces of an external abstract superclass, so without this the holder would
                // have no javax.sql.DataSource bean type and @Inject @Named("X") DataSource stays
                // unsatisfied at build time.
                // NOT final: a CDI managed bean must stay subclassable. When the deployment has
                // interceptors (e.g. mansart-transactions' @Transactional), Vauban wraps beans for
                // interception, and a final bean fails the proxyability check at container build
                // (DefinitionException "must not be final"). Mirrors the non-final @Default MansartPoolHolder.
                pw.println("public class " + className + " extends " + BASE_HOLDER
                        + " implements javax.sql.DataSource {");
                pw.println("    public " + className + "() {");
                pw.println("        super(" + elements.getConstantExpression(name) + ");");
                pw.println("    }");
                pw.println("}");
            }
        } catch (IOException e) {
            messager.printMessage(Diagnostic.Kind.ERROR,
                    "Failed to generate named DataSource holder " + fqcn + ": " + e.getMessage());
        }
    }

    /** Turns a datasource name into a valid Java identifier fragment for the class name. */
    private static String sanitize(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append(Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return sb.toString();
    }
}
