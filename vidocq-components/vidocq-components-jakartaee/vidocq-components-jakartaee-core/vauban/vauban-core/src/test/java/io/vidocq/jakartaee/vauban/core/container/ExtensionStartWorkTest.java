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
package io.vidocq.jakartaee.vauban.core.container;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vidocq.jakartaee.vauban.api.ExtensionPhase;
import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor;
import io.vidocq.jakartaee.vauban.core.extensions.ExtensionAsks;
import io.vidocq.jakartaee.vauban.core.extensions.SyntheticMetadataSerializer;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import io.vidocq.jakartaee.vauban.indexer.IndexBuilder;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.ClassConfig;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.Parameters;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanCreator;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticObserver;
import jakarta.enterprise.inject.spi.EventContext;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An archive every source of which the processor saw: the extensions ran at compile, and the start runs again those that
 * asked there, in {@code @Enhancement}, whether they ran at build time. {@link #archive()} writes what the processor does.
 */
@DisplayName("The start runs an extension that asked at compile on the classes it saw there (BUG-20261205-72)")
class ExtensionStartWorkTest {

    @Retention(RetentionPolicy.RUNTIME)
    @interface Marked {
    }

    /** No bean, and in no list of bean classes: only the metadata names it to the start. */
    @Marked
    public interface Contract {
        String phase();
    }

    /** Registers a {@link Contract} and an observer that say where they were registered. */
    public abstract static class PhaseExtension implements BuildCompatibleExtension {
        String phase = "";

        void register(SyntheticComponents components) {
            if (phase.isEmpty()) {
                return;
            }
            components.addBean(Contract.class).type(Contract.class).scope(Dependent.class)
                    .withParam(ContractCreator.PHASE, phase).createWith(ContractCreator.class);
            components.addObserver(Startup.class).withParam(ContractCreator.PHASE, phase)
                    .observeWith(StartObserver.class);
        }
    }

    public static class AskingExtension extends PhaseExtension {
        @Enhancement(types = Object.class, withAnnotations = Marked.class)
        public void find(ClassConfig type) {
            phase = ExtensionPhase.isBuildTime() ? "build" : "start";
        }

        @Synthesis
        public void synthesize(SyntheticComponents components) {
            register(components);
        }
    }

    /** Asks in a later phase: it computes from the beans, which a freeze and a start show it anyway. */
    public static class LaterAskingExtension implements BuildCompatibleExtension {
        static final Set<Boolean> ASKED = new HashSet<>();

        @Synthesis
        public void synthesize(SyntheticComponents components) {
            ASKED.add(ExtensionPhase.isBuildTime());
        }
    }

    public static class ContractCreator implements SyntheticBeanCreator<Contract> {
        static final String PHASE = "phase";

        @Override
        public Contract create(Instance<Object> lookup, Parameters params) {
            var phase = params.get(PHASE, String.class);
            return () -> phase;
        }
    }

    public static class StartObserver implements SyntheticObserver<Startup> {
        static final List<String> NOTIFIED = new CopyOnWriteArrayList<>();

        static List<String> notified() {
            return List.copyOf(NOTIFIED);
        }

        @Override
        public void observe(EventContext<Startup> event, Parameters params) {
            NOTIFIED.add(params.get(ContractCreator.PHASE, String.class));
        }
    }

    private static final List<Class<?>> EXTENSIONS = List.of(AskingExtension.class, LaterAskingExtension.class);

    @TempDir
    Path directory;

    @AfterEach
    void forget() {
        StartObserver.NOTIFIED.clear();
        LaterAskingExtension.ASKED.clear();
    }

    /** What the extensions do at compile. */
    private static BceProcessor.Result compiled() {
        var loader = ExtensionStartWorkTest.class.getClassLoader();
        var contract = IndexLookup.classFiles(loader).apply(DotName.of(Contract.class.getName())).orElseThrow();
        var index = new IndexBuilder().add(contract).build();
        return ExtensionPhase.atBuildTime(() -> BceProcessor.process(EXTENSIONS, List.of(), index, loader, Map.of(),
                List.of()));
    }

    /** The output of the application's compilation. */
    private URLClassLoader archive() throws IOException {
        var result = compiled();
        var metadata = directory.resolve(SyntheticMetadataSerializer.METADATA_PATH);
        Files.createDirectories(metadata.getParent());
        Files.write(directory.resolve(SyntheticMetadataSerializer.BCE_PROCESSED_MARKER), new byte[0]);
        try (var out = Files.newOutputStream(metadata)) {
            SyntheticMetadataSerializer.write(result.syntheticBeans(), result.syntheticObservers(), result.startWork(),
                    out);
        }
        return new URLClassLoader(new URL[] {directory.toUri().toURL()}, getClass().getClassLoader());
    }

    @Test
    @DisplayName("the compilation notes the classes of the extension that asked in @Enhancement, and tells a recording")
    void theCompilationNotesTheExtensionsThatAsked() {
        var asked = new HashSet<Class<?>>();

        var result = ExtensionAsks.recordingInto(asked, ExtensionStartWorkTest::compiled);

        assertEquals(Map.of(AskingExtension.class.getName(), new TreeSet<>(Set.of(Contract.class.getName()))),
                result.startWork());
        assertEquals(Set.copyOf(EXTENSIONS), asked);
    }

    private static VaubanContainerBuilder deployment(ClassLoader loader) {
        return VaubanContainer.builder().classLoader(loader).scanClasspath().addBeanClass(AskingExtension.class)
                .addBeanClass(LaterAskingExtension.class);
    }

    @Test
    @DisplayName("the start runs that extension alone, frozen or not, and what it registered at compile gives way")
    void theStartRunsTheExtensionThatAsked() throws IOException {
        try (var loader = archive()) {
            LaterAskingExtension.ASKED.clear();
            assertStartedByTheExtension(loader);

            var outcome = deployment(loader).freezeExtensions(directory);
            assertTrue(outcome.frozen(), outcome.reason());
            assertEquals(List.of(AskingExtension.class.getName()), outcome.startExtensions());
            assertStartedByTheExtension(loader);
            assertTrue(LaterAskingExtension.ASKED.isEmpty(), "what it did at compile stands");
        }
    }

    private static void assertStartedByTheExtension(ClassLoader loader) {
        StartObserver.NOTIFIED.clear();
        try (var container = deployment(loader).build()) {
            assertEquals(List.of(AskingExtension.class.getName()), container.extensionsAtStart().ranAtStart());
            assertEquals("start", container.select(Contract.class).phase());
        }
        assertEquals(List.of("start"), StartObserver.notified());
    }

    @Test
    @DisplayName("a deployment without that extension keeps what it registered at compile")
    void withoutTheExtensionItsComponentsStay() throws IOException {
        try (var loader = archive();
                var container = VaubanContainer.builder().classLoader(loader).scanClasspath().build()) {
            assertEquals("build", container.select(Contract.class).phase());
        }
        assertEquals(List.of("build"), StartObserver.notified());
    }

    @Test
    @DisplayName("a class of the metadata that is not in the deployment is left out")
    void aMissingClassIsLeftOut() throws IOException {
        try (var loader = archive()) {
            var metadata = directory.resolve(SyntheticMetadataSerializer.METADATA_PATH);
            Files.writeString(metadata, Files.readString(metadata).replace(
                    "startExtension." + AskingExtension.class.getName() + "=",
                    "startExtension." + AskingExtension.class.getName() + "=com.acme.Gone,"));
            try (var container = VaubanContainer.builder().classLoader(loader).scanClasspath()
                    .addBeanClass(AskingExtension.class).build()) {
                assertEquals("start", container.select(Contract.class).phase());
            }
        }
    }
}
