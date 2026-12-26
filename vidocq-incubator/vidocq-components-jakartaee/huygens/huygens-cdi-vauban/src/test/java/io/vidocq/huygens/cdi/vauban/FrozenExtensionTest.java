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
package io.vidocq.huygens.cdi.vauban;

import io.vidocq.vauban.core.container.VaubanContainer;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H4 (PLAN.md): the extension as the build freezes it — the start loads what it
 * did instead of running it, and the application behaves the same (Vidocq/vauban#288).
 * Proves in particular that the {@code @Asynchronous} interceptor, registered through
 * {@code ScannedClasses.add}, survives the freeze.
 */
class FrozenExtensionTest {

    private static final String BCE_SERVICE =
            "META-INF/services/jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension";
    private static final String PROVIDER_SERVICE =
            "META-INF/services/io.vidocq.vauban.api.VaubanComponentProvider";
    private static final String BEANS_LIST = "META-INF/vauban-beans.list";

    @TempDir
    Path tmp;

    private Path classes;

    /** A start's view of the application: its resources from its own path only, as a packaged application has. */
    private static final class ApplicationLoader extends URLClassLoader {
        ApplicationLoader(Path classes) throws IOException {
            super(new URL[] {classes.toUri().toURL()}, FrozenExtensionTest.class.getClassLoader());
        }

        @Override
        public URL getResource(String name) {
            return findResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            return findResources(name);
        }
    }

    private static Path root(Class<?> type) throws Exception {
        return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Copies the class files of {@code types} into the application, each under its own package. */
    private void copy(Class<?>... types) throws Exception {
        for (Class<?> type : types) {
            String file = type.getName().replace('.', '/') + ".class";
            Path target = classes.resolve(file);
            Files.createDirectories(target.getParent());
            Files.copy(root(type).resolve(file), target);
        }
    }

    private void application() throws Exception {
        copy(HuygensCdiExtension.class, DefaultManagedExecutorServiceCreator.class,
                DefaultManagedScheduledExecutorServiceCreator.class, DefaultContextServiceCreator.class,
                ManagedExecutorServiceDisposer.class, ManagedScheduledExecutorServiceDisposer.class,
                HuygensAsynchronousInterceptor.class, FrozenAsyncBean.class);
        // The APT-generated provider service file: the frozen start resolves the build-time
        // client proxies of the default resources from the application path only.
        Path providerService = root(HuygensCdiExtension.class).resolve(PROVIDER_SERVICE);
        Path target = classes.resolve(PROVIDER_SERVICE);
        Files.createDirectories(target.getParent());
        Files.copy(providerService, target);
        // The BCE, read by the class path scan (the module path uses `provides`).
        Files.createDirectories(classes.resolve(BCE_SERVICE).getParent());
        Files.writeString(classes.resolve(BCE_SERVICE), HuygensCdiExtension.class.getName() + "\n");
        // What the annotation processor writes: the beans of the archive, read by scanClasspath().
        Files.writeString(classes.resolve(BEANS_LIST),
                HuygensAsynchronousInterceptor.class.getName() + "\n" + FrozenAsyncBean.class.getName() + "\n");
    }

    @BeforeEach
    void output() throws IOException {
        classes = Files.createDirectories(tmp.resolve("classes"));
    }

    private void freeze() throws Exception {
        try (var loader = new ApplicationLoader(classes)) {
            var outcome = VaubanContainer.builder().classLoader(loader).scanClasspath()
                    .freezeExtensions(classes, List.of());
            assertTrue(outcome.frozen(), outcome.reason());
        }
    }

    @Test
    void the_scanned_application_without_a_record_runs_the_extension_at_start() throws Exception {
        application();

        try (var loader = new ApplicationLoader(classes);
             var container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertFalse(container.extensionsAtStart().frozen(), "no record: the extension runs at start");
            assertEquals("ok", container.select(ManagedExecutorService.class)
                    .submit(() -> "ok").get(5, TimeUnit.SECONDS));
        }
    }

    /** The same application, plus a definition with qualifiers and its consumer. */
    private void applicationWithDefinitions() throws Exception {
        application();
        copy(DefinedExecutorApplication.class, DefinedExecutorConsumer.class,
                MyQualifier.class, MyContextQualifier.class);
        Files.writeString(classes.resolve(BEANS_LIST),
                HuygensAsynchronousInterceptor.class.getName() + "\n" + FrozenAsyncBean.class.getName() + "\n"
                        + DefinedExecutorApplication.class.getName() + "\n"
                        + DefinedExecutorConsumer.class.getName() + "\n");
    }

    /** The same application, plus a JNDI-only definition (no qualifiers). */
    private void applicationWithJndiOnlyDefinition() throws Exception {
        applicationWithDefinitions();
        copy(JndiOnlyDefinitionApplication.class);
        Files.writeString(classes.resolve(BEANS_LIST),
                HuygensAsynchronousInterceptor.class.getName() + "\n" + FrozenAsyncBean.class.getName() + "\n"
                        + DefinedExecutorApplication.class.getName() + "\n"
                        + DefinedExecutorConsumer.class.getName() + "\n"
                        + JndiOnlyDefinitionApplication.class.getName() + "\n");
    }

    @Test
    void a_frozen_jndi_only_definition_keeps_its_internal_binding() throws Exception {
        applicationWithJndiOnlyDefinition();
        freeze();

        try (var loader = new ApplicationLoader(classes);
             var container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertTrue(container.extensionsAtStart().frozen(), String.valueOf(container.extensionsAtStart().note()));
            assertEquals(List.of(), container.extensionsAtStart().ranAtStart());

            assertEquals(1, container.getBeanManager()
                    .getBeans(ManagedExecutorService.class,
                            new HuygensBindingLiteral("java:module/concurrent/JndiOnly"))
                    .size(), "the @HuygensBinding qualifier and its member value survive the freeze");
            assertEquals(3, container.select(HuygensDefinitions.class).definitions().size(),
                    "the definitions listing is re-registered from the record");
        }
    }

    @Test
    void a_frozen_definition_with_qualifiers_still_produces_its_bean() throws Exception {
        applicationWithDefinitions();
        freeze();

        try (var loader = new ApplicationLoader(classes);
             var container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertTrue(container.extensionsAtStart().frozen(), String.valueOf(container.extensionsAtStart().note()));
            assertEquals(List.of(), container.extensionsAtStart().ranAtStart());

            var consumer = container.select(DefinedExecutorConsumer.class);
            assertTrue(consumer.allInjected(), "the defined beans are re-registered from the record");
            assertEquals("defined", consumer.runTask());
        }
    }

    @Test
    void the_start_loads_the_frozen_extension_and_the_application_behaves_the_same() throws Exception {
        application();
        freeze();

        try (var loader = new ApplicationLoader(classes);
             var container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertTrue(container.extensionsAtStart().frozen(), String.valueOf(container.extensionsAtStart().note()));
            assertEquals(List.of(), container.extensionsAtStart().ranAtStart());

            // The default resources are still injectable.
            assertEquals("ok", container.select(ManagedExecutorService.class)
                    .submit(() -> "ok").get(5, TimeUnit.SECONDS));

            // The @Asynchronous interceptor, registered through ScannedClasses.add at build,
            // still intercepts: the body runs on the executor's virtual thread.
            var bean = container.select(FrozenAsyncBean.class);
            assertEquals("true:frozen", bean.greet("frozen").get(5, TimeUnit.SECONDS));
        }
    }
}
