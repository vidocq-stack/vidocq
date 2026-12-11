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
package io.vidocq.runtime.junit;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The configuration a {@code @VidocqTest} class starts its application with: its {@code properties}, sorted, so that
 * two classes that list the same ones share one start. JUnit loads the test classes before any of them runs, so the
 * configuration is read from the class file, without loading the class: the class loader that loads it depends on it.
 *
 * @param properties the {@code key=value} properties, sorted
 */
record TestConfiguration(List<String> properties) {

    private static final String ANNOTATION = "L" + VidocqTest.class.getName().replace('.', '/') + ";";
    private static final String OBJECT = "java/lang/Object";

    TestConfiguration {
        properties = properties.stream().sorted().toList();
    }

    /**
     * The configuration of {@code className}: its own {@code @VidocqTest}, else its superclasses' (the annotation is
     * {@code @Inherited}), else, for a nested class, its enclosing class's. Empty when none has it, or when the class
     * file cannot be read.
     *
     * @param resources the class loader whose resources hold the class files
     */
    static Optional<TestConfiguration> of(String className, ClassLoader resources) {
        String internal = className.replace('.', '/');
        while (true) {
            Optional<TestConfiguration> found = ofHierarchy(internal, resources);
            int nested = internal.lastIndexOf('$');
            if (found.isPresent() || nested < 0) {
                return found;
            }
            internal = internal.substring(0, nested);
        }
    }

    private static Optional<TestConfiguration> ofHierarchy(String internalName, ClassLoader resources) {
        String current = internalName;
        while (current != null && !OBJECT.equals(current)) {
            ClassModel model = read(current, resources);
            if (model == null) {
                return Optional.empty();
            }
            Optional<TestConfiguration> own = annotationOf(model, resources);
            if (own.isPresent()) {
                return own;
            }
            current = model.superclass().map(ClassEntry::asInternalName).orElse(null);
        }
        return Optional.empty();
    }

    private static ClassModel read(String internalName, ClassLoader resources) {
        try (InputStream in = resources.getResourceAsStream(internalName + ".class")) {
            return in == null ? null : ClassFile.of().parse(in.readAllBytes());
        } catch (IOException | IllegalArgumentException _) {
            return null; // unreadable: not a class this support starts an application for
        }
    }

    /**
     * The class's own {@code @VidocqTest}, else the one of an annotation of the class that carries it (a composed
     * annotation, one level deep).
     */
    private static Optional<TestConfiguration> annotationOf(ClassModel model, ClassLoader resources) {
        Optional<TestConfiguration> direct = directAnnotationOf(model);
        if (direct.isPresent()) {
            return direct;
        }
        for (Annotation annotation : annotations(model)) {
            String descriptor = annotation.className().stringValue();
            if (descriptor.startsWith("L") && descriptor.endsWith(";") && !platform(descriptor)) {
                ClassModel composed = read(descriptor.substring(1, descriptor.length() - 1), resources);
                Optional<TestConfiguration> found = composed == null ? Optional.empty() : directAnnotationOf(composed);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    private static boolean platform(String descriptor) {
        return descriptor.startsWith("Ljava/") || descriptor.startsWith("Ljakarta/")
                || descriptor.startsWith("Lorg/junit/");
    }

    private static List<Annotation> annotations(ClassModel model) {
        return model.findAttribute(Attributes.runtimeVisibleAnnotations())
                .map(RuntimeVisibleAnnotationsAttribute::annotations)
                .orElse(List.of());
    }

    private static Optional<TestConfiguration> directAnnotationOf(ClassModel model) {
        return annotations(model).stream()
                .filter(annotation -> ANNOTATION.equals(annotation.className().stringValue()))
                .findFirst()
                .map(TestConfiguration::properties);
    }

    private static TestConfiguration properties(Annotation annotation) {
        List<String> properties = new ArrayList<>();
        for (AnnotationElement element : annotation.elements()) {
            if ("properties".equals(element.name().stringValue())
                    && element.value() instanceof AnnotationValue.OfArray array) {
                for (AnnotationValue value : array.values()) {
                    if (value instanceof AnnotationValue.OfString string) {
                        properties.add(string.stringValue());
                    }
                }
            }
        }
        return new TestConfiguration(properties);
    }

    /**
     * Refuses the keys that act only when a JVM starts: the application runs in the test JVM, which has started.
     *
     * @throws IllegalArgumentException naming the first such key, and {@code @VidocqIntegrationTest}
     */
    static void checkInProcess(List<String> properties) {
        for (String property : properties) {
            String key = key(property);
            if (key.startsWith("java.") || key.startsWith("jdk.") || key.startsWith("sun.")) {
                throw new IllegalArgumentException(key + " acts when a JVM starts: @VidocqTest runs in the test JVM."
                        + " Use @VidocqIntegrationTest(properties) for it.");
            }
        }
    }

    /**
     * The properties as keys and values, the spaces around {@code =} left out; a property without {@code =} has an
     * empty value.
     */
    Map<String, String> asMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (String property : properties) {
            int equals = property.indexOf('=');
            map.put(key(property), equals < 0 ? "" : property.substring(equals + 1).strip());
        }
        return map;
    }

    private static String key(String property) {
        int equals = property.indexOf('=');
        return (equals < 0 ? property : property.substring(0, equals)).strip();
    }
}
