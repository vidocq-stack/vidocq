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
package io.vidocq.runtime.core;

import io.vidocq.jakartaee.vauban.classloader.VaubanLayerFactory;
import io.vidocq.jakartaee.vauban.classloader.spi.PluginContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Vidocq.run from an IDE with vidocq.app.layer=all (spec §4, tests 1 and 6). */
@DisplayName("Vidocq.run — vidocq.app.layer=all")
class VidocqAppLayerAllTest {

    @Test
    @DisplayName("the reload's thread warning suggests vidocq.app.layer.keep only under all")
    void theThreadWarningSuggestsAPinOnlyUnderAll() {
        String all = VidocqAppLayer.leakedThreadsWarning(List.of("acme-pages-poller"), LayerSplit.Mode.ALL);
        String classes = VidocqAppLayer.leakedThreadsWarning(List.of("acme-pages-poller"), LayerSplit.Mode.CLASSES);

        assertTrue(all.contains("acme-pages-poller"), all);
        assertTrue(all.endsWith("Stop them when the application stops, or keep their library in the parent layer"
                + " with vidocq.app.layer.keep."), all);
        assertTrue(classes.contains("1 thread(s) still hold the previous application layer"), classes);
        assertTrue(classes.contains("acme-pages-poller"), classes);
        assertTrue(classes.endsWith("Stop them when the application stops."), classes);
        assertFalse(classes.contains("vidocq.app.layer.keep"), classes);
    }

    @Test
    @DisplayName("a pinned module and what it reads stay; only the application moves")
    void anExtensionClosureStays(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.web"), "acme.app.Main");
        var web = TestModules.explodedModule(dir, "acme.web", List.of(), "acme.web.Page");
        var ext = TestModules.explodedModule(dir, "org.acme.ext", List.of("acme.web"), "org.acme.ext.Ext");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, web, ext), ModuleFinder.of(), Set.of("acme.app", "org.acme.ext"));

        var pinned = new LinkedHashMap<String, String>();
        var moved = VidocqAppLayer.applicationPaths(config, "acme.app", LayerSplit.Mode.ALL,
                List.of("org.acme.ext"), pinned);

        assertEquals(Set.of(app.toRealPath()), real(moved),
                "org.acme.ext is pinned, and it reads acme.web: both stay, only the application moves");
        assertEquals(Map.of("org.acme.ext", "vidocq.app.layer.keep"), pinned);
    }

    /**
     * {@code vidocq.app.modules} replaced the detection with a list of modules that no launcher of ours wrote
     * (Vidocq/vidocq#663): it is gone, and a trampoline launch moves its own module and its libraries whatever the
     * property names.
     */
    @Test
    @DisplayName("vidocq.app.modules is gone: the detection moves the caller's module whatever it names")
    void theDetectionTakesNoListOfModules(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.lib"), "acme.app.Main");
        var lib = TestModules.explodedModule(dir, "acme.lib", List.of(), "acme.lib.Lib");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, lib), ModuleFinder.of(), Set.of("acme.app"));
        ModuleLayer launched = ModuleLayer.boot().defineModulesWithOneLoader(config,
                ClassLoader.getSystemClassLoader());
        Class<?> trampoline = launched.findLoader("acme.app").loadClass("acme.app.Main");
        String previous = System.setProperty("vidocq.app.modules", "acme.lib");
        try {
            assertTrue(VidocqAppLayer.installFromBootLayer(trampoline));

            assertEquals(Set.of("acme.app", "acme.lib"), VidocqAppLayer.installedLayer().modules().stream()
                    .map(Module::getName).collect(java.util.stream.Collectors.toSet()));
        } finally {
            VidocqAppLayer.resetForReload();
            if (previous == null) {
                System.clearProperty("vidocq.app.modules");
            } else {
                System.setProperty("vidocq.app.modules", previous);
            }
        }
    }

    @Test
    @DisplayName("an automatic module stays in the boot layer: its twin would clash")
    void automaticModulesStay(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("flowserver"), "acme.app.Main");
        var flow = TestModules.automaticJar(dir, "flowserver.jar", "com.vaadin.flow.Server");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, flow), ModuleFinder.of(), Set.of("acme.app"));

        var moved = VidocqAppLayer.applicationPaths(config, "acme.app", LayerSplit.Mode.ALL, List.of(),
                new LinkedHashMap<>());

        assertEquals(Set.of(app.toRealPath()), real(moved));
    }

    @Test
    @DisplayName("an unset mode is all: the libraries move, nothing else is told")
    void unsetIsAll(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.pricing"), "acme.app.Main");
        var pricing = TestModules.explodedModule(dir, "acme.pricing", List.of(), "acme.pricing.Price");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, pricing), ModuleFinder.of(), Set.of("acme.app"));
        var warnings = new java.util.ArrayList<String>();

        var moved = VidocqAppLayer.applicationPaths(config, "acme.app", null, List.of(), new LinkedHashMap<>(),
                warnings::add);

        assertEquals(Set.of(app.toRealPath(), pricing.toRealPath()), real(moved));
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    @DisplayName("the default degrades to classes with a warning when a pin reads the application; all, asked for, fails")
    void theDefaultDegradesButARequestFails(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of(), "acme.app.Main");
        var pricing = TestModules.explodedModule(dir, "acme.pricing", List.of("acme.app"), "acme.pricing.Price");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, pricing), ModuleFinder.of(), Set.of("acme.app", "acme.pricing"));
        var warnings = new java.util.ArrayList<String>();

        var moved = VidocqAppLayer.applicationPaths(config, "acme.app", "", List.of("acme.pricing"),
                new LinkedHashMap<>(), warnings::add);

        assertEquals(real(VidocqAppLayer.applicationPaths(config, "acme.app")), real(moved));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("vidocq.app.layer=classes"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains("acme.pricing"), warnings.getFirst());
        var pins = List.of("acme.pricing");
        var pinnedOut = new LinkedHashMap<String, String>();
        var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> VidocqAppLayer.applicationPaths(config, "acme.app", "all", pins, pinnedOut, warnings::add));
        assertTrue(failure.getMessage().contains("acme.pricing"), failure.getMessage());
    }

    @Test
    @DisplayName("the IDE launch and the build-time split (run, dev, package) leave the same modules in the parent layer")
    void oneDefinitionOfTheRuntime(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.lib", "io.vidocq.fake.brick"), "acme.app.Main");
        var lib = TestModules.explodedModule(dir, "acme.lib", List.of(), "acme.lib.Lib");
        var brick = TestModules.explodedModule(dir, "io.vidocq.fake.brick", List.of("acme.codec"),
                "io.vidocq.fake.brick.Brick");
        var codec = TestModules.explodedModule(dir, "acme.codec", List.of(), "acme.codec.Codec");
        var jakarta = TestModules.explodedModule(dir, "jakarta.fake.api", List.of(), "jakarta.fake.Api");
        var mp = TestModules.explodedModule(dir, "org.eclipse.microprofile.fake", List.of(), "org.eclipse.microprofile.fake.Mp");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, lib, brick, codec, jakarta, mp), ModuleFinder.of(), Set.of("acme.app"));
        var candidates = new java.util.ArrayList<LayerSplit.Candidate>();
        for (Path p : List.of(app, lib, brick, codec, jakarta, mp)) {
            candidates.add(LayerSplit.candidate(p, null));
        }
        var buildTime = LayerSplit.split(candidates, Set.of("acme.app"), List.of(), Map.of());

        var ide = VidocqAppLayer.applicationPaths(config, "acme.app", null, List.of(), new LinkedHashMap<>(),
                m -> { });

        assertEquals(Set.of("io.vidocq.fake.brick", "acme.codec", "jakarta.fake.api", "org.eclipse.microprofile.fake"),
                buildTime.parentNames(), "the runtime, the bricks, and what they read");
        assertEquals(real(buildTime.applicationPaths()), real(ide),
                "the application and its library move, in the IDE launch and in the build-time split alike");
    }

    @Test
    @DisplayName("classes keeps today's policy")
    void classesIsToday(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.pricing"), "acme.app.Main");
        var pricing = TestModules.explodedModule(dir, "acme.pricing", List.of(), "acme.pricing.Price");
        Configuration config = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(app, pricing), ModuleFinder.of(), Set.of("acme.app"));

        assertEquals(real(VidocqAppLayer.applicationPaths(config, "acme.app")),
                real(VidocqAppLayer.applicationPaths(config, "acme.app", LayerSplit.Mode.CLASSES, List.of(),
                        new LinkedHashMap<>())));
    }

    @Test
    @DisplayName("a library read by a brick and by the application is defined once: the application gets the brick's Class")
    void aSharedLibraryIsDefinedOnce(@TempDir Path dir) throws Exception {
        var app = TestModules.explodedModule(dir, "acme.app", List.of("acme.codec"), "acme.app.Main");
        var brick = TestModules.explodedModule(dir, "io.vidocq.fake.brick", List.of("acme.codec"),
                "io.vidocq.fake.brick.Brick");
        var codec = TestModules.explodedModule(dir, "acme.codec", List.of(), "acme.codec.Codec");
        var candidates = List.of(LayerSplit.candidate(app, null), LayerSplit.candidate(brick, null),
                LayerSplit.candidate(codec, null));
        var split = LayerSplit.split(candidates, Set.of("acme.app"), List.of(), Map.of());

        Configuration parentConfig = ModuleLayer.boot().configuration().resolve(
                ModuleFinder.of(split.parentPaths().toArray(Path[]::new)), ModuleFinder.of(), split.parentNames());
        ModuleLayer parent = ModuleLayer.boot().defineModulesWithOneLoader(parentConfig,
                ClassLoader.getSystemClassLoader());
        var appLayer = VaubanLayerFactory.createAppLayer(split.applicationPaths(), parent,
                parent.findLoader("acme.codec"), PluginContext.empty());
        try {
            assertEquals(Set.of("acme.app"), appLayer.moduleNames());
            assertSame(parent.findLoader("acme.codec").loadClass("acme.codec.Codec"),
                    Class.forName("acme.codec.Codec", false, appLayer.loader()),
                    "one Codec class: the application layer reads the parent's");
        } finally {
            appLayer.loader().close();
        }
    }

    private static Set<Path> real(List<Path> paths) {
        return paths.stream().map(p -> {
            try {
                return p.toRealPath();
            } catch (java.io.IOException _) {
                return p.toAbsolutePath().normalize();
            }
        }).collect(java.util.stream.Collectors.toSet());
    }
}
