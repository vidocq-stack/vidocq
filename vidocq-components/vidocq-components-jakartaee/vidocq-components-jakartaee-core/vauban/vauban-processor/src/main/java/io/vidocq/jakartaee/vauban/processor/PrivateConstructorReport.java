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
package io.vidocq.jakartaee.vauban.processor;

import io.vidocq.jakartaee.vauban.indexer.codegen.ComponentCollector;
import io.vidocq.jakartaee.vauban.indexer.codegen.ProvidedClass;

import javax.annotation.processing.ProcessingEnvironment;
import javax.tools.Diagnostic;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * What the build says about the beans the container builds through a private constructor (vauban#694).
 *
 * <p>The generated provider of a package cannot call a private constructor in source: the container builds such a bean
 * by reflection, through the lookup that provider grants. That needs no {@code opens} and it is legal, but it is the one
 * thing a bean can still leave to reflection, so the build says which beans do, at the level
 * {@code -Avauban.privateConstructors=allow|warn|error} chooses: one note for the module ({@code allow}, the default), a
 * warning for each bean ({@code warn}), or an error for each ({@code error}, for a build that proves nothing is left to
 * reflection).
 */
final class PrivateConstructorReport {

    /** The option that chooses the level. */
    static final String OPTION = "vauban.privateConstructors";

    private static final String LOG_PREFIX = "[Vauban] ";
    private static final String HOW_IT_IS_BUILT = "built by reflection through a private constructor";
    private static final String CURE = "To build the bean without reflection, make its constructor package-private, or "
            + "add an @Inject constructor that is not private. Keeping it is legal: the container builds the bean "
            + "through the lookup that the generated provider of its package grants, and the module needs no opens.";

    /** How a bean built through a private constructor is reported. */
    private enum Level {
        ALLOW(null), WARN(Diagnostic.Kind.WARNING), ERROR(Diagnostic.Kind.ERROR);

        private final Diagnostic.Kind kind;

        Level(Diagnostic.Kind kind) {
            this.kind = kind;
        }
    }

    private final ProcessingEnvironment processingEnv;
    private final Level level;

    /** Reads the option, and stops the build on a value that does not exist, once. */
    PrivateConstructorReport(ProcessingEnvironment processingEnv) {
        this.processingEnv = processingEnv;
        this.level = levelOf(processingEnv);
    }

    private static Level levelOf(ProcessingEnvironment processingEnv) {
        var value = processingEnv.getOptions().get(OPTION);
        if (value == null || value.isBlank()) {
            return Level.ALLOW;
        }
        try {
            return Level.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException _) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    LOG_PREFIX + OPTION + " must be allow, warn or error, not " + value);
            return Level.ALLOW;
        }
    }

    /** Reports the beans among {@code beans} whose constructor is private, in name order. */
    void report(List<ProvidedClass> beans) {
        var reflective = beans.stream()
                .filter(bean -> ComponentCollector.usesPrivateConstructor(bean.classInfo()))
                .sorted(Comparator.comparing(ProvidedClass::sourceFqn))
                .toList();
        if (reflective.isEmpty()) {
            return;
        }
        if (level == Level.ALLOW) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, LOG_PREFIX + note(reflective));
            return;
        }
        for (var bean : reflective) {
            var element = TypeLookup.typeElementByBinaryName(processingEnv.getElementUtils(), bean.fqn());
            var message = LOG_PREFIX + bean.sourceFqn() + " is " + HOW_IT_IS_BUILT + ". " + CURE
                    + " -Avauban.privateConstructors=allow accepts it.";
            if (element == null) {
                processingEnv.getMessager().printMessage(level.kind, message);
            } else {
                processingEnv.getMessager().printMessage(level.kind, message, element);
            }
        }
    }

    private static String note(List<ProvidedClass> reflective) {
        var names = reflective.stream().map(ProvidedClass::sourceFqn).collect(Collectors.joining(", "));
        var count = reflective.size();
        return count + (count == 1 ? " bean is " : " beans are ") + HOW_IT_IS_BUILT + ": " + names + ". " + CURE
                + " -Avauban.privateConstructors=warn reports each bean in a warning, error stops the build.";
    }
}
