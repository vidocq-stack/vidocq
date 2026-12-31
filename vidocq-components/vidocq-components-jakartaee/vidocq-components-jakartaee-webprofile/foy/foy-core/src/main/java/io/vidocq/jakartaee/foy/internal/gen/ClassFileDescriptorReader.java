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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor.Kind;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.GenericFilter;
import jakarta.servlet.GenericServlet;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.HttpMethodConstraintElement;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletContextAttributeListener;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.ServletRequestAttributeListener;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.ServletSecurity.EmptyRoleSemantic;
import jakarta.servlet.annotation.ServletSecurity.TransportGuarantee;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpSessionAttributeListener;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.constant.ClassDesc;
import java.net.URL;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decodes Servlet annotations from class bytes ({@code java.lang.classfile}) — no reflection.
 *
 * <p>This is the runtime twin of the build-time {@code foy-processor}: for the same class it
 * produces the same {@link WebComponentDescriptor}. Class files only store the annotation
 * elements that were written explicitly, so the defaults declared by the Servlet 6.1 and
 * Jakarta Annotations definitions are applied here.
 *
 * <p>{@code @ServletSecurity} is the one {@code @Inherited} Servlet annotation: for a servlet it is
 * resolved along the superclass chain, the nearest declaration replacing any above it (section
 * 13.4.1). Each class is read through its own module and class loader. Only for a class of that chain
 * whose bytes cannot be read is the annotation taken from the loaded class, so that a constraint is
 * never dropped; and for a class from a directory, whose class file dev mode may rewrite while the class
 * runs, the loaded class's declaration wins over the bytes'. Where the loaded classes may have lost their
 * annotations (a native image), a servlet that has no readable bytes is refused rather than guessed
 * unprotected. A class built on another copy of the Servlet API than the container's is refused.
 *
 * <p>Failures fall into two categories:
 * <ul>
 *   <li><b>unreadable bytes</b> — unreachable, malformed or stale class bytes (including enum
 *       constant names unknown to the running Servlet API): {@link #read(Class)} returns empty,
 *       or a plain descriptor carrying only the {@code @ServletSecurity} the class has or inherits,
 *       and logs at {@code DEBUG};</li>
 *   <li><b>annotation misuse</b> forbidden by the specification — both {@code value} and
 *       {@code urlPatterns}, {@code @WebServlet}/{@code @WebFilter}/{@code @WebListener} on a class
 *       of the wrong type, {@code DENY} with {@code rolesAllowed}, invalid or duplicate HTTP method
 *       constraints: an {@link IllegalArgumentException} naming the class and the rule is thrown,
 *       which fails the deployment.</li>
 * </ul>
 */
public final class ClassFileDescriptorReader {

    private static final System.Logger LOG = System.getLogger(ClassFileDescriptorReader.class.getName());

    private static final String ANN = "Ljakarta/servlet/annotation/";
    private static final String WEB_SERVLET = ANN + "WebServlet;";
    private static final String WEB_FILTER = ANN + "WebFilter;";
    private static final String WEB_LISTENER = ANN + "WebListener;";
    private static final String MULTIPART = ANN + "MultipartConfig;";
    private static final String SECURITY = ANN + "ServletSecurity;";
    private static final String HANDLES_TYPES = ANN + "HandlesTypes;";
    private static final String DECLARE_ROLES = "Ljakarta/annotation/security/DeclareRoles;";
    private static final String RUN_AS = "Ljakarta/annotation/security/RunAs;";
    private static final String VALUE = "value";

    /** The listener interfaces a {@code @WebListener} class must implement at least one of. */
    private static final List<Class<?>> LISTENERS = List.of(
            ServletContextListener.class, ServletContextAttributeListener.class,
            ServletRequestListener.class, ServletRequestAttributeListener.class,
            HttpSessionListener.class, HttpSessionAttributeListener.class, HttpSessionIdListener.class);

    /** The superclasses of the Servlet API, which declare no {@code @ServletSecurity}: the walk up stops there. */
    private static final Set<Class<?>> UNSECURED_ROOTS = Set.of(Object.class, GenericServlet.class, HttpServlet.class);

    /** The container's Servlet types a component extends or implements, by name: another class of one of these names is a second copy. */
    private static final Map<String, Class<?>> CONTAINER_TYPES = containerTypes();

    private static Map<String, Class<?>> containerTypes() {
        var types = new HashMap<String, Class<?>>();
        for (Class<?> c : List.of(Servlet.class, GenericServlet.class, HttpServlet.class, Filter.class,
                GenericFilter.class, HttpFilter.class, ServletContainerInitializer.class)) {
            types.put(c.getName(), c);
        }
        for (Class<?> c : LISTENERS) {
            types.put(c.getName(), c);
        }
        return Map.copyOf(types);
    }

    private ClassFileDescriptorReader() {
    }

    /**
     * Whether {@code type} implements one of the Servlet listener interfaces a {@code @WebListener} class must implement
     * (Servlet 6.1 section 8.1.4), which are those the container calls. Another {@code java.util.EventListener}, such as
     * a {@code javax.servlet} listener, is never called.
     *
     * @param type a class
     * @return true when the container calls it as a listener
     */
    public static boolean isServletListener(Class<?> type) {
        return LISTENERS.stream().anyMatch(l -> l.isAssignableFrom(type));
    }

    /**
     * Reads the descriptor of a web component from its class bytes.
     *
     * @param type the component class
     * @return the descriptor; empty if the class is not a web component, or if its class bytes are
     *         not reachable (e.g. generated/hidden class), malformed or stale and it neither has nor
     *         inherits a {@code @ServletSecurity}
     * @throws IllegalArgumentException if the class misuses the Servlet annotations (see the class
     *         documentation)
     */
    public static Optional<WebComponentDescriptor> read(Class<?> type) {
        return read(type, annotationsMayBeDropped());
    }

    /**
     * As {@link #read(Class)}. {@code annotationsMayBeDropped} says that the loaded classes may not keep their
     * annotations, as in a native image: a class of a servlet's chain whose bytes cannot be read, and whose loaded
     * class declares no {@code @ServletSecurity}, is then refused, since it may have lost one (BUG-20261210-156).
     *
     * @throws IllegalArgumentException as {@link #read(Class)}, and for such a class
     */
    static Optional<WebComponentDescriptor> read(Class<?> type, boolean annotationsMayBeDropped) {
        requireContainerServletApi(type);
        Optional<byte[]> bytes = bytesOf(type);
        if (bytes.isEmpty()) {
            return securityOnly(type, annotationsMayBeDropped);
        }
        try {
            return Optional.ofNullable(decode(parse(bytes.get(), type), type, annotationsMayBeDropped));
        } catch (MalformedBytesException e) {
            LOG.log(System.Logger.Level.DEBUG, e.getMessage(), e.getCause());
            return securityOnly(type, annotationsMayBeDropped);
        }
    }

    /**
     * Whether the running image may have dropped the annotations of its classes: a GraalVM native image, which sets
     * {@code org.graalvm.nativeimage.imagecode}, keeps them only for the classes its configuration names. A JVM always
     * keeps them.
     */
    private static boolean annotationsMayBeDropped() {
        return System.getProperty("org.graalvm.nativeimage.imagecode") != null;
    }

    /**
     * Fails when {@code type} is built on another copy of the Servlet API than the container's: a class or interface
     * of its hierarchy has the name of one of the container's Servlet types ({@code Servlet}, {@code HttpServlet},
     * {@code Filter}, a listener interface, ...) but is another class. Such a class is no servlet, filter or listener
     * to the container: its superclasses would not be walked for {@code @ServletSecurity}, and its annotations, of
     * that other copy, could not be read from the loaded class (BUG-20261210-155).
     *
     * @param type a class of the application
     * @throws IllegalArgumentException naming the class and the other copy
     */
    public static void requireContainerServletApi(Class<?> type) {
        Class<?> foreign = foreignServletType(type, new HashSet<>());
        if (foreign != null) {
            throw new IllegalArgumentException(type.getName() + " is built on another copy of the Servlet API than"
                    + " the container's: its " + foreign.getName() + " comes from " + foreign.getClassLoader()
                    + ", so the container can neither serve it nor read its @ServletSecurity; remove the Servlet API"
                    + " from the application, the container provides it");
        }
    }

    /** The first type of {@code type}'s hierarchy named like a container Servlet type but another class; {@code null}. */
    private static Class<?> foreignServletType(Class<?> type, Set<Class<?>> seen) {
        for (Class<?> c = type; c != null && c != Object.class && seen.add(c); c = c.getSuperclass()) {
            Class<?> own = CONTAINER_TYPES.get(c.getName());
            if (own != null) {
                return own == c ? null : c;
            }
            for (Class<?> implemented : c.getInterfaces()) {
                Class<?> foreign = foreignServletType(implemented, seen);
                if (foreign != null) {
                    return foreign;
                }
            }
        }
        return null;
    }

    /**
     * For a class whose own bytes cannot be read: a plain descriptor with the {@code @ServletSecurity}
     * a servlet has or inherits; empty without one, or for another class.
     */
    private static Optional<WebComponentDescriptor> securityOnly(Class<?> type, boolean annotationsMayBeDropped) {
        ServletSecurityElement security = Servlet.class.isAssignableFrom(type)
                ? inheritedSecurity(type, null, annotationsMayBeDropped) : null;
        if (security == null) {
            return Optional.empty();
        }
        Kind kind = ServletContainerInitializer.class.isAssignableFrom(type) ? Kind.INITIALIZER : Kind.PLAIN;
        return Optional.of(WebComponentDescriptor.plain().withKind(kind).withServletSecurity(security));
    }

    /**
     * Reads the descriptor of a web component from the given class bytes; also used to read
     * {@code @HandlesTypes}.
     *
     * @param classBytes the bytes of {@code type}'s class file
     * @param type       the class the bytes describe
     * @return the descriptor, or {@code null} when the class is not a web component
     * @throws IllegalArgumentException if the bytes are malformed, stale or do not describe
     *         {@code type}, or if the class misuses the Servlet annotations
     */
    static WebComponentDescriptor read(byte[] classBytes, Class<?> type) {
        try {
            return decode(parse(classBytes, type), type, annotationsMayBeDropped());
        } catch (MalformedBytesException e) {
            throw new IllegalArgumentException(e.getMessage(), e.getCause());
        }
    }

    /** Unreachable, malformed or stale class bytes — as opposed to annotation misuse. */
    private static final class MalformedBytesException extends RuntimeException {
        MalformedBytesException(String message, Throwable cause) {
            super(message, cause, false, false);
        }
    }

    /**
     * Loads the class file bytes of a type through its module, then its class loader.
     *
     * @return the bytes, empty when not reachable (hidden, array or primitive type, or no class
     *         file resource)
     */
    static Optional<byte[]> bytesOf(Class<?> type) {
        if (type.isHidden() || type.isArray() || type.isPrimitive()) {
            return Optional.empty();
        }
        String resource = type.getName().replace('.', '/') + ".class";
        try (InputStream in = open(type, resource)) {
            return in == null ? Optional.empty() : Optional.of(in.readAllBytes());
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot read class bytes of " + type.getName(), e);
            return Optional.empty();
        }
    }

    private static InputStream open(Class<?> type, String resource) throws IOException {
        InputStream in = type.getModule().getResourceAsStream(resource);
        if (in == null && type.getClassLoader() != null) {
            in = type.getClassLoader().getResourceAsStream(resource);
        }
        return in;
    }

    // ---------------------------------------------------------------- phase 1: bytes to values

    /**
     * The decoded class: access flags, superclass internal name, and the runtime-visible
     * annotations by descriptor, each as element name to plain value ({@code String},
     * {@code Integer}, {@code Long}, {@code Boolean}, enum constant name, class binary name,
     * {@code List} for arrays, {@code Map} for nested annotations).
     */
    private record Parsed(int flags, String superclass, Map<String, Map<String, Object>> annotations) {
    }

    private static Parsed parse(byte[] bytes, Class<?> type) {
        String expected = type.getName().replace('.', '/');
        try {
            ClassModel model = ClassFile.of().parse(bytes);
            if (!model.thisClass().asInternalName().equals(expected)) {
                throw new MalformedBytesException("class bytes describe " + model.thisClass().asInternalName()
                        + ", not " + expected, null);
            }
            var annotations = new HashMap<String, Map<String, Object>>();
            model.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent(attr -> {
                for (Annotation a : attr.annotations()) {
                    annotations.put(a.classSymbol().descriptorString(), elements(a));
                }
            });
            String superclass = model.superclass().map(c -> c.asInternalName()).orElse(null);
            return new Parsed(model.flags().flagsMask(), superclass, annotations);
        } catch (MalformedBytesException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new MalformedBytesException("malformed class bytes for " + type.getName(), e);
        }
    }

    /** Resolves an enum constant name; an unknown name means stale or foreign class bytes. */
    private static <E extends Enum<E>> E constant(Class<E> enumType, String name, Class<?> type) {
        try {
            return Enum.valueOf(enumType, name);
        } catch (IllegalArgumentException e) {
            throw new MalformedBytesException("unknown " + enumType.getSimpleName() + " constant '" + name
                    + "' in the class bytes of " + type.getName(), e);
        }
    }

    private static Map<String, Object> elements(Annotation a) {
        var out = new LinkedHashMap<String, Object>();
        for (AnnotationElement e : a.elements()) {
            out.put(e.name().stringValue(), value(e.value()));
        }
        return out;
    }

    private static Object value(AnnotationValue v) {
        return switch (v) {
            case AnnotationValue.OfString s -> s.stringValue();
            case AnnotationValue.OfInt i -> i.intValue();
            case AnnotationValue.OfLong l -> l.longValue();
            case AnnotationValue.OfBoolean b -> b.booleanValue();
            case AnnotationValue.OfEnum e -> e.constantName().stringValue();
            case AnnotationValue.OfClass c -> binaryName(c.classSymbol());
            case AnnotationValue.OfArray a -> a.values().stream().map(ClassFileDescriptorReader::value).toList();
            case AnnotationValue.OfAnnotation n -> elements(n.annotation());
            default -> null; // element types the Servlet annotations never use
        };
    }

    /** The binary name ({@code Class.getName()} form) of a class or interface, as the processor emits it. */
    private static String binaryName(ClassDesc d) {
        if (d.isArray()) {
            return binaryName(d.componentType()) + "[]";
        }
        if (d.isPrimitive()) {
            return d.displayName();
        }
        String s = d.descriptorString();
        return s.substring(1, s.length() - 1).replace('/', '.');
    }

    // ---------------------------------------------------------------- phase 2: values to descriptor

    private static WebComponentDescriptor decode(Parsed p, Class<?> type, boolean annotationsMayBeDropped) {
        Kind kind = kind(p, type);
        if (kind == null) {
            return securityOfANonComponent(p, type, annotationsMayBeDropped);
        }
        Map<String, Object> webServlet = p.annotations().get(WEB_SERVLET);
        Map<String, Object> main = webServlet != null ? webServlet : p.annotations().get(WEB_FILTER);
        MainElements e = main == null ? MainElements.NONE : mainElements(main, kind, type);
        Map<String, Object> multipart = p.annotations().get(MULTIPART);
        Map<String, Object> roles = p.annotations().get(DECLARE_ROLES);
        Map<String, Object> runAs = p.annotations().get(RUN_AS);
        return new WebComponentDescriptor(kind, e.name(), e.patterns(), e.params(), e.load(), e.async(),
                e.dispatchers(), e.servletNames(),
                multipart == null ? null : multipart(multipart),
                componentSecurity(type, p, annotationsMayBeDropped),
                roles == null ? List.of() : strings(roles, VALUE),
                runAs == null ? null : string(runAs, VALUE, null),
                handlesTypes(p, type));
    }

    /**
     * A servlet that is no component (an enum or a record, which {@link #kind} leaves out, and carries no
     * {@code @WebServlet}) still has the {@code @ServletSecurity} it declares or inherits: a plain descriptor holding
     * it, as for a class whose bytes cannot be read; {@code null} without one, or for another class.
     */
    private static WebComponentDescriptor securityOfANonComponent(Parsed p, Class<?> type,
                                                                  boolean annotationsMayBeDropped) {
        if (!Servlet.class.isAssignableFrom(type)) {
            return null;
        }
        ServletSecurityElement security = inheritedSecurity(type, p, annotationsMayBeDropped);
        return security == null ? null : WebComponentDescriptor.plain().withServletSecurity(security);
    }

    /**
     * The kind of component {@code type} is: the kind of its Servlet annotation, else
     * {@code INITIALIZER} or {@code PLAIN} for a plain class; {@code null} when it is not a component.
     *
     * @throws IllegalArgumentException when the class does not implement what its annotation requires
     */
    private static Kind kind(Parsed p, Class<?> type) {
        boolean servlet = Servlet.class.isAssignableFrom(type);
        boolean filter = Filter.class.isAssignableFrom(type);
        boolean listener = isServletListener(type);
        if (p.annotations().get(WEB_SERVLET) != null) {
            return annotated(Kind.SERVLET, servlet, "@WebServlet", type, Servlet.class.getName());
        }
        if (p.annotations().get(WEB_FILTER) != null) {
            return annotated(Kind.FILTER, filter, "@WebFilter", type, Filter.class.getName());
        }
        if (p.annotations().get(WEB_LISTENER) != null) {
            return annotated(Kind.LISTENER, listener, "@WebListener", type, "a Servlet listener interface");
        }
        if (!isPlainClass(p)) {
            return null;
        }
        if (ServletContainerInitializer.class.isAssignableFrom(type)) {
            return Kind.INITIALIZER;
        }
        return servlet || filter || listener ? Kind.PLAIN : null;
    }

    /** {@code kind} when {@code implemented}; else the misuse of {@code annotation} on {@code type}. */
    private static Kind annotated(Kind kind, boolean implemented, String annotation, Class<?> type, String required) {
        if (!implemented) {
            throw new IllegalArgumentException(annotation + " requires " + type.getName() + " to implement " + required);
        }
        return kind;
    }

    /** The elements of a {@code @WebServlet} or {@code @WebFilter}, with the Servlet 6.1 defaults applied. */
    private record MainElements(String name, List<String> patterns, Map<String, String> params, int load,
                                boolean async, Set<DispatcherType> dispatchers, List<String> servletNames) {
        /** No {@code @WebServlet} nor {@code @WebFilter}. */
        static final MainElements NONE = new MainElements(null, List.of(), Map.of(), Integer.MIN_VALUE, false,
                Set.of(), List.of());
    }

    /** Decodes {@code main}, the {@code @WebServlet} ({@code kind == SERVLET}) or {@code @WebFilter} of {@code type}. */
    private static MainElements mainElements(Map<String, Object> main, Kind kind, Class<?> type) {
        List<String> value = strings(main, VALUE);
        List<String> urlPatterns = strings(main, "urlPatterns");
        if (!value.isEmpty() && !urlPatterns.isEmpty()) {
            throw new IllegalArgumentException(type.getName()
                    + ": 'value' and 'urlPatterns' must not be used together on the same annotation");
        }
        List<String> patterns = value.isEmpty() ? urlPatterns : value;
        String declared = string(main, kind == Kind.SERVLET ? "name" : "filterName", "");
        String name = declared.isEmpty() ? type.getName() : declared;
        boolean async = main.get("asyncSupported") instanceof Boolean b && b;
        Map<String, String> params = initParams(main);
        if (kind == Kind.SERVLET) {
            int declaredLoad = main.get("loadOnStartup") instanceof Integer i ? i : -1;
            return new MainElements(name, patterns, params, declaredLoad < 0 ? Integer.MIN_VALUE : declaredLoad,
                    async, Set.of(), List.of());
        }
        List<String> servletNames = strings(main, "servletNames");
        var types = EnumSet.noneOf(DispatcherType.class);
        for (String t : strings(main, "dispatcherTypes")) {
            types.add(constant(DispatcherType.class, t, type));
        }
        return new MainElements(name, patterns, params, Integer.MIN_VALUE, async,
                types.isEmpty() ? Set.of(DispatcherType.REQUEST) : types, servletNames);
    }

    /** The {@code initParams} of {@code main}, by name in declaration order. */
    private static Map<String, String> initParams(Map<String, Object> main) {
        var params = new LinkedHashMap<String, String>();
        for (Object o : list(main, "initParams")) {
            if (o instanceof Map<?, ?> param) {
                params.put(string(param, "name", ""), string(param, VALUE, ""));
            }
        }
        return params;
    }

    /** The {@code @HandlesTypes} classes of any initializer, whatever its kind: a {@code @WebListener} may also be the jar's initializer. */
    private static List<String> handlesTypes(Parsed p, Class<?> type) {
        Map<String, Object> handles = p.annotations().get(HANDLES_TYPES);
        if (handles == null || !ServletContainerInitializer.class.isAssignableFrom(type)) {
            return List.of();
        }
        return strings(handles, VALUE);
    }

    /** Whether an unannotated class may be a component: concrete, neither enum nor record. */
    private static boolean isPlainClass(Parsed p) {
        int excluded = ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT | ClassFile.ACC_ENUM
                | ClassFile.ACC_ANNOTATION;
        return (p.flags() & excluded) == 0 && !"java/lang/Record".equals(p.superclass());
    }

    private static MultipartConfigElement multipart(Map<String, Object> m) {
        return new MultipartConfigElement(string(m, "location", ""),
                m.get("maxFileSize") instanceof Long l ? l : -1L,
                m.get("maxRequestSize") instanceof Long l ? l : -1L,
                m.get("fileSizeThreshold") instanceof Integer i ? i : 0);
    }

    /** The {@code @ServletSecurity} of a component: a servlet inherits it, another class has only its own. */
    private static ServletSecurityElement componentSecurity(Class<?> type, Parsed p, boolean annotationsMayBeDropped) {
        if (Servlet.class.isAssignableFrom(type)) {
            return inheritedSecurity(type, p, annotationsMayBeDropped);
        }
        Map<String, Object> own = p.annotations().get(SECURITY);
        return own == null ? null : security(own, type);
    }

    /**
     * The {@code @ServletSecurity} found from {@code type} up: that of the nearest class of its
     * superclass chain, itself included, which declares one; {@code null} without one. For a component a build-time
     * record describes: a class whose bytes cannot be read and whose loaded class shows no annotation counts as
     * declaring none, even where annotations may be dropped, the record standing for the build's view.
     *
     * @throws IllegalArgumentException when that declaration is misused, or {@code type} is built on another copy of
     *                                  the Servlet API
     */
    static ServletSecurityElement inheritedSecurity(Class<?> type) {
        requireContainerServletApi(type);
        return inheritedSecurity(type, null, false);
    }

    /**
     * As {@link #inheritedSecurity(Class)}; {@code own} is the decoded bytes of {@code type}, or {@code null} to read
     * them; with {@code annotationsMayBeDropped}, a class whose bytes cannot be read and whose loaded class shows no
     * {@code @ServletSecurity} is refused.
     */
    private static ServletSecurityElement inheritedSecurity(Class<?> type, Parsed own, boolean annotationsMayBeDropped) {
        for (Class<?> c = type; c != null && !UNSECURED_ROOTS.contains(c); c = c.getSuperclass()) {
            ServletSecurityElement declared = declaredSecurity(c, c == type ? own : null, type,
                    annotationsMayBeDropped);
            if (declared != null) {
                return declared;
            }
        }
        return null;
    }

    /**
     * The {@code @ServletSecurity} {@code c} itself declares, {@code null} without one: from its class bytes, else
     * from the loaded class. For a class from a directory, whose class file a build may rewrite while the loaded class
     * runs (dev mode compiles in place), the loaded class's declaration wins over the bytes': bytes of the next version
     * that drop or weaken the constraint do not apply before that version is loaded (BUG-20261210-154).
     *
     * @throws IllegalArgumentException when the declaration is misused; with {@code annotationsMayBeDropped}, when
     *                                  {@code c} has no readable bytes and its loaded class shows no declaration
     */
    private static ServletSecurityElement declaredSecurity(Class<?> c, Parsed parsed, Class<?> servlet,
                                                           boolean annotationsMayBeDropped) {
        try {
            Parsed p = parsed != null ? parsed : bytesOf(c).map(b -> parse(b, c)).orElse(null);
            if (p != null) {
                Map<String, Object> m = p.annotations().get(SECURITY);
                ServletSecurityElement fromBytes = m == null ? null : security(m, c);
                ServletSecurityElement loaded = rewritableInPlace(c) ? LoadedServletSecurity.declaredBy(c) : null;
                return loaded != null ? loaded : fromBytes;
            }
        } catch (MalformedBytesException e) {
            LOG.log(System.Logger.Level.DEBUG, e.getMessage(), e.getCause());
        }
        ServletSecurityElement loaded = LoadedServletSecurity.declaredBy(c);
        if (loaded == null && annotationsMayBeDropped) {
            throw new IllegalArgumentException(servlet.getName() + ": cannot tell whether " + c.getName()
                    + " declares @ServletSecurity: its class file cannot be read and this image may have dropped its"
                    + " annotations; build it with foy-processor on the annotation processor path, whose companion"
                    + " records its constraint, or keep its class file as a resource of the image");
        }
        return loaded;
    }

    /**
     * Whether the class file of {@code c} may be rewritten while {@code c} runs: {@code c} comes from a directory
     * ({@code file:} code source ending with {@code /}), where a build or dev mode compiles in place. A class from a
     * jar, or without code source, is not.
     */
    private static boolean rewritableInPlace(Class<?> c) {
        ProtectionDomain domain = c.getProtectionDomain();
        CodeSource source = domain == null ? null : domain.getCodeSource();
        URL location = source == null ? null : source.getLocation();
        return location != null && "file".equals(location.getProtocol()) && location.getPath().endsWith("/");
    }

    private static ServletSecurityElement security(Map<String, Object> m, Class<?> type) {
        HttpConstraintElement classConstraint = m.get(VALUE) instanceof Map<?, ?> c
                ? constraint(c, VALUE, "@HttpConstraint", type)
                : new HttpConstraintElement(EmptyRoleSemantic.PERMIT, TransportGuarantee.NONE);
        var methods = new ArrayList<HttpMethodConstraintElement>();
        try {
            for (Object o : list(m, "httpMethodConstraints")) {
                if (o instanceof Map<?, ?> mc) {
                    methods.add(new HttpMethodConstraintElement(string(mc, VALUE, ""),
                            constraint(mc, "emptyRoleSemantic", "@HttpMethodConstraint", type)));
                }
            }
            return new ServletSecurityElement(classConstraint, methods);
        } catch (MalformedBytesException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            // empty or duplicate HTTP method names
            throw new IllegalArgumentException(type.getName() + ": invalid @ServletSecurity: " + e.getMessage(), e);
        }
    }

    /** Rebuilds an {@code HttpConstraintElement}; {@code @HttpConstraint} names its semantic {@code value}. */
    private static HttpConstraintElement constraint(Map<?, ?> m, String semanticKey, String annotation,
                                                    Class<?> type) {
        EmptyRoleSemantic semantic = constant(EmptyRoleSemantic.class,
                string(m, semanticKey, EmptyRoleSemantic.PERMIT.name()), type);
        String[] roles = strings(m, "rolesAllowed").toArray(String[]::new);
        if (semantic == EmptyRoleSemantic.DENY && roles.length > 0) {
            throw new IllegalArgumentException(type.getName() + ": " + annotation
                    + " must not combine the DENY empty-role semantic with rolesAllowed");
        }
        return new HttpConstraintElement(semantic,
                constant(TransportGuarantee.class, string(m, "transportGuarantee", TransportGuarantee.NONE.name()), type),
                roles);
    }

    private static String string(Map<?, ?> m, String key, String fallback) {
        return m.get(key) instanceof String s ? s : fallback;
    }

    private static List<?> list(Map<?, ?> m, String key) {
        return m.get(key) instanceof List<?> l ? l : List.of();
    }

    private static List<String> strings(Map<?, ?> m, String key) {
        var out = new ArrayList<String>();
        for (Object o : list(m, key)) {
            if (o instanceof String s) {
                out.add(s);
            }
        }
        return out;
    }
}
