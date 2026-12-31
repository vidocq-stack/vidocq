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
package io.vidocq.jakartaee.vauban.core.extensions;

import io.vidocq.jakartaee.vauban.core.annotation.AnnotationValues;
import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;
import jakarta.enterprise.event.TransactionPhase;

import java.io.*;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Serializes and deserializes synthetic bean/observer metadata to a properties-based
 * text format. Zero external dependencies — uses only JDK APIs.
 *
 * <h2>Format</h2>
 * <pre>
 * bean.0.beanClass=com.example.MyBean
 * bean.0.creator=com.example.MyCreator
 * bean.0.scope=jakarta.enterprise.context.ApplicationScoped
 * bean.0.types=com.example.MyBean,java.lang.Object
 * bean.0.qualifiers=38:19:com.example.Channel5:value7:s:alpha
 * bean.0.param.key=S:hello
 * observer.0.eventType=com.example.MyEvent
 * observer.0.observer=com.example.MyObserver
 * observer.1.eventType=java.util.List&lt;? extends java.lang.Number&gt;
 * observer.1.transactionPhase=AFTER_SUCCESS
 * </pre>
 *
 * <p>An observed type is written in the notation of {@code ObservedTypeNotation}. The qualifiers of a bean
 * or an observer are written with their member values, as {@link SyntheticParamCodec#encodeAnnotations}
 * writes them (BUG-20261111-01); the comma-separated names earlier versions wrote still read.</p>
 *
 * <h2>Extensions that left work for the start</h2>
 * <pre>
 * startExtension.com.example.MyExtension=com.example.First,com.example.Second
 * bean.0.startExtension=com.example.MyExtension
 * </pre>
 * The extension asked whether it runs at build time in {@code @Enhancement}: the start runs it again on the classes it
 * saw, and what it registered here stands only where it does not run (BUG-20261205-72). An earlier version reads the
 * components and ignores these keys.
 *
 * <h2>Param encoding</h2>
 * See {@link SyntheticParamCodec}.
 */
public final class SyntheticMetadataSerializer {

    public static final String METADATA_PATH = "META-INF/vauban-synthetic-metadata.properties";
    public static final String BCE_PROCESSED_MARKER = "META-INF/vauban-bce-processed";

    private static final String BEAN = "bean.";
    private static final String OBSERVER = "observer.";
    private static final String QUALIFIERS = ".qualifiers";
    private static final String PRIORITY = ".priority";
    /**
     * {@code bean.N.priorityDeclared}: whether the bean was given a priority, 0 included (BUG-20261113-14). Metadata of
     * an earlier version has none, and its {@code .priority} of 0 stood for no priority.
     */
    private static final String PRIORITY_DECLARED = ".priorityDeclared";
    private static final String EVENT_TYPE = ".eventType";
    /** {@code observer.N.transactionPhase}: written for a transactional observer only (Vidocq/vidocq#1239). */
    private static final String TRANSACTION_PHASE = ".transactionPhase";
    /** {@code bean.N.genericType.I}: a bean type that is no class, in the notation of {@link ObservedTypeNotation}. */
    private static final String GENERIC_TYPE = ".genericType.";

    /** The prefix of the classes an extension saw, by its name; and the extension of a component, when it is one. */
    private static final String START_EXTENSION = "startExtension";

    private SyntheticMetadataSerializer() {}

    // ---- Write ----

    public static void write(List<VaubanSyntheticBeanBuilder<?>> beans,
                             List<VaubanSyntheticObserverBuilder<?>> observers,
                             OutputStream os) throws IOException {
        write(beans, observers, Map.of(), os);
    }

    /** @param startWork by name, the extensions that left work for the start, with the names of the classes they saw */
    public static void write(List<VaubanSyntheticBeanBuilder<?>> beans,
                             List<VaubanSyntheticObserverBuilder<?>> observers,
                             Map<String, Set<String>> startWork,
                             OutputStream os) throws IOException {
        var props = new Properties();
        startWork.forEach((extension, classes) ->
                props.setProperty(START_EXTENSION + "." + extension, String.join(",", classes)));

        props.setProperty("bean.count", String.valueOf(beans.size()));
        for (int i = 0; i < beans.size(); i++) {
            var bean = BEAN + i;
            writeBeanBuilder(props, bean, beans.get(i));
            writeStartExtension(props, bean, beans.get(i).getSourceExtension(), startWork);
        }

        props.setProperty("observer.count", String.valueOf(observers.size()));
        for (int i = 0; i < observers.size(); i++) {
            var observer = OBSERVER + i;
            writeObserverBuilder(props, observer, observers.get(i));
            writeStartExtension(props, observer, observers.get(i).getSourceExtension(), startWork);
        }

        // No date and sorted keys: two builds of the same sources write the same bytes (BUG-20261117-12).
        os.write(PropertiesText.sorted("Vauban synthetic metadata, generated at compile time by APT", props)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void writeStartExtension(Properties props, String prefix, Class<?> source,
                                            Map<String, Set<String>> startWork) {
        if (source != null && startWork.containsKey(source.getName())) {
            props.setProperty(prefix + "." + START_EXTENSION, source.getName());
        }
    }

    private static void writeBeanBuilder(Properties props, String prefix,
                                          VaubanSyntheticBeanBuilder<?> builder) {
        props.setProperty(prefix + ".beanClass", builder.getBeanClass().getName());
        if (builder.getCreatorClass() != null) {
            props.setProperty(prefix + ".creator", builder.getCreatorClass().getName());
        }
        if (builder.getDisposerClass() != null) {
            props.setProperty(prefix + ".disposer", builder.getDisposerClass().getName());
        }
        if (builder.getScopeAnnotation() != null) {
            props.setProperty(prefix + ".scope", builder.getScopeAnnotation().getName());
        }

        var typeNames = new ArrayList<String>();
        for (var type : builder.getTypes()) {
            if (type instanceof Class<?> cls) {
                typeNames.add(cls.getName());
            }
        }
        // Types given through the language model: at build time, the only way to name a class the
        // compilation is still producing. A class type is written by name and loaded at run time like
        // the others (BUG-20261008-01). Any other one, a parameterized type first, keeps its shape in the
        // notation the observed types use: a bean typed Optional<String> must still be one when no
        // extension runs at start to say it again (VAU-PERF-005).
        int generic = 0;
        for (var type : builder.getIndexTypes()) {
            if (type instanceof io.vidocq.jakartaee.vauban.indexer.model.TypeInfo.ClassType(
                    io.vidocq.jakartaee.vauban.indexer.model.DotName(var className))) {
                if (!typeNames.contains(className)) {
                    typeNames.add(className);
                }
            } else {
                props.setProperty(prefix + GENERIC_TYPE + generic++, ObservedTypeNotation.write(type));
            }
        }
        props.setProperty(prefix + ".types", String.join(",", typeNames));

        writeQualifiers(props, prefix, builder.getQualifiers());

        if (builder.getName() != null) {
            props.setProperty(prefix + ".name", builder.getName());
        }
        props.setProperty(prefix + ".alternative", String.valueOf(builder.isAlternative()));
        props.setProperty(prefix + PRIORITY, String.valueOf(builder.getPriority()));
        props.setProperty(prefix + PRIORITY_DECLARED, String.valueOf(builder.isPriorityDeclared()));

        writeParams(props, prefix, "synthetic bean " + builder.getBeanClass().getName(), builder.getParams());
    }

    private static void writeObserverBuilder(Properties props, String prefix,
                                              VaubanSyntheticObserverBuilder<?> builder) {
        // In the notation the boot reads back, every shape the index form has: a class as before, a parameterized
        // type, a wildcard, an array, a type variable (VAU-OBS-005).
        props.setProperty(prefix + EVENT_TYPE, ObservedTypeNotation.write(builder.getEventTypeInfo()));

        if (builder.getObserverClass() != null) {
            props.setProperty(prefix + ".observer", builder.getObserverClass().getName());
        }

        writeQualifiers(props, prefix, builder.getQualifiers());

        props.setProperty(prefix + PRIORITY, String.valueOf(builder.getPriority()));
        props.setProperty(prefix + ".async", String.valueOf(builder.isAsync()));
        if (builder.getTransactionPhase() != TransactionPhase.IN_PROGRESS) {
            props.setProperty(prefix + TRANSACTION_PHASE, builder.getTransactionPhase().name());
        }

        writeParams(props, prefix, "synthetic observer of " + builder.getEventType().getTypeName(), builder.getParams());
    }

    /**
     * The qualifiers with their member values, in the form of {@link SyntheticParamCodec#encodeAnnotations}:
     * {@code @PersistenceBinding("unit:a")} and {@code @PersistenceBinding("unit:b")} are two qualifiers, and
     * the type name alone matches no injection point (BUG-20261111-01).
     */
    private static void writeQualifiers(Properties props, String prefix, Set<Annotation> qualifiers) {
        if (qualifiers.isEmpty()) {
            return;
        }
        var infos = new ArrayList<AnnotationInfo>();
        for (var qualifier : qualifiers) {
            infos.add(AnnotationValues.infoOf(qualifier));
        }
        props.setProperty(prefix + QUALIFIERS, SyntheticParamCodec.encodeAnnotations(infos));
    }

    /** The qualifiers of {@code prefix}; the names an earlier version wrote read as qualifiers with no member. */
    private static List<AnnotationInfo> readQualifiers(Properties props, String prefix) {
        return SyntheticParamCodec.decodeAnnotations(props.getProperty(prefix + QUALIFIERS, ""));
    }

    private static List<String> names(List<AnnotationInfo> annotations) {
        return annotations.stream().map(annotation -> annotation.name().value()).toList();
    }

    /**
     * @throws IllegalArgumentException when a param is of no type {@code withParam} accepts: it is
     *                                  refused, never dropped (BUG-20261008-02)
     */
    private static void writeParams(Properties props, String prefix, String owner, Map<String, Object> params) {
        for (var entry : params.entrySet()) {
            String encoded;
            try {
                encoded = SyntheticParamCodec.encode(entry.getValue());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(owner + ", param '" + entry.getKey() + "': " + e.getMessage(), e);
            }
            if (encoded != null) {
                props.setProperty(prefix + ".param." + entry.getKey(), encoded);
            }
        }
    }

    // ---- Read ----

    public static List<SyntheticBeanDescriptor> readBeans(InputStream is) throws IOException {
        var props = new Properties();
        props.load(new InputStreamReader(is, StandardCharsets.UTF_8));
        return readBeans(props);
    }

    /** The bean types that are no class, in their index form; none in the metadata of an earlier version. */
    private static List<io.vidocq.jakartaee.vauban.indexer.model.TypeInfo> readGenericTypes(Properties props, String prefix) {
        var types = new ArrayList<io.vidocq.jakartaee.vauban.indexer.model.TypeInfo>();
        for (int i = 0; ; i++) {
            String notation = props.getProperty(prefix + GENERIC_TYPE + i);
            if (notation == null) {
                return types;
            }
            types.add(ObservedTypeNotation.read(notation));
        }
    }

    /** By name, the extensions that left work for the start, with the names of the classes they saw at compile. */
    public static Map<String, List<String>> readStartWork(Properties props) {
        var startWork = new TreeMap<String, List<String>>();
        for (var key : props.stringPropertyNames()) {
            if (key.startsWith(START_EXTENSION + ".")) {
                startWork.put(key.substring(START_EXTENSION.length() + 1), parseList(props.getProperty(key)));
            }
        }
        return startWork;
    }

    /** Whether one of the extensions {@code running} at this start registers the component {@code prefix} again. */
    private static boolean registeredAgain(Properties props, String prefix, Set<String> running) {
        var source = props.getProperty(prefix + "." + START_EXTENSION);
        return source != null && running.contains(source);
    }

    public static List<SyntheticBeanDescriptor> readBeans(Properties props) {
        return readBeans(props, Set.of());
    }

    /** The beans but those of the extensions named {@code running}, which register them again at this start. */
    public static List<SyntheticBeanDescriptor> readBeans(Properties props, Set<String> running) {
        int count = Integer.parseInt(props.getProperty("bean.count", "0"));
        var beans = new ArrayList<SyntheticBeanDescriptor>();

        for (int i = 0; i < count; i++) {
            var prefix = BEAN + i;
            if (registeredAgain(props, prefix, running)) {
                continue;
            }
            var qualifiers = readQualifiers(props, prefix);
            int priority = Integer.parseInt(props.getProperty(prefix + PRIORITY, "0"));
            String declared = props.getProperty(prefix + PRIORITY_DECLARED);
            beans.add(new SyntheticBeanDescriptor(
                    props.getProperty(prefix + ".beanClass"),
                    props.getProperty(prefix + ".creator"),
                    props.getProperty(prefix + ".disposer"),
                    props.getProperty(prefix + ".scope"),
                    parseList(props.getProperty(prefix + ".types", "")),
                    names(qualifiers),
                    readParams(props, prefix),
                    Boolean.parseBoolean(props.getProperty(prefix + ".alternative", "false")),
                    priority,
                    declared == null ? priority != 0 : Boolean.parseBoolean(declared),
                    props.getProperty(prefix + ".name"),
                    qualifiers,
                    readGenericTypes(props, prefix)
            ));
        }

        return beans;
    }

    public static List<SyntheticObserverDescriptor> readObservers(Properties props) {
        return readObservers(props, Set.of());
    }

    /** The observers but those of the extensions named {@code running}, which register them again at this start. */
    public static List<SyntheticObserverDescriptor> readObservers(Properties props, Set<String> running) {
        int count = Integer.parseInt(props.getProperty("observer.count", "0"));
        var observers = new ArrayList<SyntheticObserverDescriptor>();

        for (int i = 0; i < count; i++) {
            var prefix = OBSERVER + i;
            if (registeredAgain(props, prefix, running)) {
                continue;
            }
            var qualifiers = readQualifiers(props, prefix);
            observers.add(new SyntheticObserverDescriptor(
                    props.getProperty(prefix + EVENT_TYPE),
                    props.getProperty(prefix + ".observer"),
                    names(qualifiers),
                    readParams(props, prefix),
                    Integer.parseInt(props.getProperty(prefix + PRIORITY,
                            String.valueOf(jakarta.interceptor.Interceptor.Priority.APPLICATION))),
                    Boolean.parseBoolean(props.getProperty(prefix + ".async", "false")),
                    qualifiers,
                    TransactionPhase.valueOf(props.getProperty(prefix + TRANSACTION_PHASE,
                            TransactionPhase.IN_PROGRESS.name()))
            ));
        }

        return observers;
    }

    private static Map<String, String> readParams(Properties props, String prefix) {
        var params = new LinkedHashMap<String, String>();
        var paramPrefix = prefix + ".param.";
        for (var key : props.stringPropertyNames()) {
            if (key.startsWith(paramPrefix)) {
                var paramName = key.substring(paramPrefix.length());
                params.put(paramName, props.getProperty(key));
            }
        }
        return params;
    }

    private static List<String> parseList(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
