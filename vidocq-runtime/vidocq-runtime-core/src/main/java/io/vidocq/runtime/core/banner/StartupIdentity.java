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
package io.vidocq.runtime.core.banner;

import io.vidocq.runtime.spi.report.LaunchMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Who is starting: the Vidocq version and build, the JVM, the launch and the application.
 * Computed once per JVM by the startup banner.
 *
 * @param vidocq      the build of {@code io.vidocq.runtime.core}, the module that carries the banner
 * @param javaVersion {@code Runtime.version()} of the running JVM
 * @param javaVendor  {@code java.vendor}, or {@code null}
 * @param launch      the resolved {@link LaunchMode} and its reason, or {@code null} when unknown
 * @param debug       the debugger segment ({@code debug *:5005}), or {@code null} without a JDWP agent
 * @param devConsole  the dev console segment ({@code devconsole :8888}), the configured address, or {@code null}
 *                    when the console is not there, is off, or asks for a free port
 * @param appName     the application's artifactId (packaged) or module name, or {@code null}
 * @param appVersion  the application's version, or {@code null}
 * @param bricks      the bricks worth a look, as {@code <brick> <describe()>}
 */
public record StartupIdentity(BuildInfo vidocq, String javaVersion, String javaVendor,
                              LaunchModeResolver.Resolution launch, String debug, String devConsole, String appName,
                              String appVersion, List<String> bricks) {

    /**
     * One known class per brick, for class-path launches, where no module tells the bricks apart.
     * Looked up without initialisation; an absent brick is skipped.
     */
    static final Map<String, List<String>> CLASS_PATH_ANCHORS = anchors();

    /** The shortest application name kept before the version when the context line is too wide. */
    private static final int MIN_NAME_COLUMNS = 8;

    /** A release {@code x.y.z}. */
    private static final Pattern RELEASE = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");

    public StartupIdentity {
        Objects.requireNonNull(vidocq, "vidocq");
        bricks = bricks == null ? List.of() : List.copyOf(bricks);
    }

    /** Collects the identity of this JVM for {@code launch}. */
    static StartupIdentity collect(StartupBanner.Launch launch) {
        BuildInfo vidocq = BuildInfo.ofClass(StartupBanner.class);
        String appName = null;
        String appVersion = null;
        Module app = launch.appModule();
        if (app != null && app.isNamed()) {
            BuildInfo info = BuildInfo.of(app);
            appName = info.artifactId() != null && !info.exploded() ? info.artifactId() : app.getName();
            appVersion = info.version();
        }
        return new StartupIdentity(vidocq, Runtime.version().toString(),
                BuildInfo.real(System.getProperty("java.vendor")), launch.launchMode(),
                launch.debug() == null ? null : launch.debug().segment(),
                launch.devConsole() == null ? null : launch.devConsole().segment(),
                appName, appVersion, bricks(vidocq, StartupBanner.class.getModule(), launch));
    }

    /** {@code Vidocq <version> (<details>)}. */
    public String identityLine() {
        return "Vidocq " + vidocq.describe();
    }

    /**
     * The identity line in at most {@code max} columns: a versioned directory of classes drops its
     * {@code last Maven build} label first (its {@code ?} stays), then the line is cut with {@code ...}.
     */
    public String identityLine(int max) {
        String line = identityLine();
        if (line.length() > max && vidocq.exploded()) {
            line = "Vidocq " + vidocq.describe(false);
        }
        return StartupBanner.fit(line, max);
    }

    /** {@code Java <version> (<vendor>)}. */
    public String java() {
        return java(true);
    }

    /**
     * {@code Java <version> [(<vendor>)] [| <mode> (<reason>)] [| debug <address>] [| devconsole <address>]
     * [| <app> [<version>]]}, whatever its width.
     */
    public String contextLine() {
        return context(true, appName, true, true, true);
    }

    /**
     * The richest context line of at most {@code max} columns. What is given up, in order: the JVM
     * vendor, then the module segments of the application name are abbreviated, then the name is
     * cut with {@code ...} (always keeping the application version), then the dev console, then the
     * debugger, then the reason of the launch mode — and with it the whole segment when the mode is
     * a {@code prod} that no signal proves; the whole line is cut last.
     *
     * <p>The vendor goes before the launch and the debugger because the line is read to know where
     * the process runs and how to attach to it: a 19-column {@code (Eclipse Adoptium)} never costs
     * the address of a debugger or the reason of a mode that would have fitted without it.
     *
     * <p>The dev console goes before the debugger: its segment is a promise, the configured address,
     * made before the bind, and the console's own URL record, which the first boot always logs, says
     * where it really listens; the debugger's address is a fact, and what attaching needs.
     *
     * <p>A {@code prod} that no signal proves has no short form: the whole segment goes with its
     * reason rather than claim, in one word, more than is known.
     */
    public String contextLine(int max) {
        String line = context(true, appName, true, true, true);
        if (line.length() <= max) {
            return line;
        }
        String fitted = withoutVendor(max, true, true, true);
        if (fitted == null) {
            fitted = withoutVendor(max, true, true, false);
        }
        if (fitted == null) {
            fitted = withoutVendor(max, true, false, false);
        }
        if (fitted == null) {
            fitted = withoutVendor(max, false, false, false);
        }
        return fitted != null ? fitted : StartupBanner.fit(context(false, appName, false, false, false), max);
    }

    /**
     * The line without the JVM vendor, the application name abbreviated then cut to keep the
     * version, or {@code null} when not even the cut name brings it within {@code max} columns.
     */
    private String withoutVendor(int max, boolean withReason, boolean withDebug, boolean withConsole) {
        String line = context(false, appName, withReason, withDebug, withConsole);
        if (line.length() <= max) {
            return line;
        }
        if (appName == null) {
            return null;
        }
        String name = abbreviate(appName);
        line = context(false, name, withReason, withDebug, withConsole);
        if (line.length() <= max) {
            return line;
        }
        int kept = name.length() - (line.length() - max) - 3;
        if (kept < MIN_NAME_COLUMNS) {
            return null;
        }
        String cut = context(false, name.substring(0, kept) + "...", withReason, withDebug, withConsole);
        return cut.length() <= max ? cut : null;
    }

    /** {@code Vidocq bricks: <brick> <describe()>, ...}, when some brick is worth a look. */
    public Optional<String> bricksLine() {
        return bricks.isEmpty() ? Optional.empty() : Optional.of("Vidocq bricks: " + String.join(", ", bricks));
    }

    /** {@code io.vidocq.tools.lc4jcdi.mcptimeserver} becomes {@code i.v.t.l.mcptimeserver}. */
    static String abbreviate(String dotted) {
        String[] parts = dotted.split("\\.", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(parts[i].charAt(0));
            }
            sb.append('.');
        }
        return sb.append(parts[parts.length - 1]).toString();
    }

    /**
     * The bricks whose version differs from the runtime's, that were built from a modified tree, or
     * that are snapshots without a commit. Bricks have independent versions, so this is information,
     * not a warning.
     */
    static List<String> bricks(BuildInfo runtime, Module core, StartupBanner.Launch launch) {
        Map<String, BuildInfo> byBrick = core.isNamed() ? bricksOfLayers(core, launch) : bricksOfClassPath();
        List<String> worthALook = new ArrayList<>();
        byBrick.forEach((brick, info) -> {
            if (worthALook(info, runtime)) {
                worthALook.add(brick + " " + info.describe());
            }
        });
        return worthALook;
    }

    /** The brick of each named module of the runtime's layers, application module excluded. */
    private static Map<String, BuildInfo> bricksOfLayers(Module core, StartupBanner.Launch launch) {
        Map<String, BuildInfo> byBrick = new LinkedHashMap<>();
        Set<ModuleLayer> layers = new LinkedHashSet<>();
        addWithParents(core.getLayer(), layers);
        addWithParents(ModuleLayer.boot(), layers);
        // Vidocq.run re-layers the application and the bricks it does not keep in the boot layer
        addWithParents(launch.appLayer(), layers);
        if (launch.appModule() != null) {
            addWithParents(launch.appModule().getLayer(), layers);
        }
        String appModule = launch.appModule() == null ? null : launch.appModule().getName();
        layers.stream()
                .flatMap(layer -> layer.modules().stream())
                .filter(m -> m.getName() != null && !m.getName().equals(appModule))
                .sorted(Comparator.comparing(Module::getName))
                .forEach(m -> {
                    String brick = brickOf(m.getName());
                    if (brick != null && !byBrick.containsKey(brick)) {
                        byBrick.put(brick, BuildInfo.of(m));
                    }
                });
        return byBrick;
    }

    /** The bricks found on the class path, through the anchor classes of each. */
    private static Map<String, BuildInfo> bricksOfClassPath() {
        Map<String, BuildInfo> byBrick = new LinkedHashMap<>();
        ClassLoader loader = StartupBanner.class.getClassLoader();
        CLASS_PATH_ANCHORS.forEach((brick, anchors) -> {
            for (String anchor : anchors) {
                try {
                    byBrick.put(brick, BuildInfo.ofClass(Class.forName(anchor, false, loader)));
                    break;
                } catch (ClassNotFoundException | LinkageError _) {
                    // this brick is not on the class path
                }
            }
        });
        return byBrick;
    }

    static boolean worthALook(BuildInfo brick, BuildInfo runtime) {
        return !(Objects.equals(brick.version(), runtime.version())
                        || earlierPatchOfTheLine(brick.version(), runtime.version()))
                || brick.isDirty()
                || (brick.snapshot() && brick.commit() == null);
    }

    /**
     * Whether {@code brick} is an earlier patch of the runtime's line ({@code 0.4.0} under {@code 0.4.1}): a patch
     * release publishes only the modules that changed, and the others keep the version of the release that last did.
     */
    static boolean earlierPatchOfTheLine(String brick, String runtime) {
        if (brick == null || runtime == null) {
            return false;
        }
        Matcher b = RELEASE.matcher(brick);
        Matcher r = RELEASE.matcher(runtime);
        return b.matches() && r.matches()
                && b.group(1).equals(r.group(1)) && b.group(2).equals(r.group(2))
                && Integer.parseInt(b.group(3)) < Integer.parseInt(r.group(3));
    }

    /**
     * The brick of a Java module: the segment after its family, {@code io.vidocq.jakartaee.<brick>.*},
     * {@code io.vidocq.microprofile.<brick>.*} or {@code io.vidocq.transport.<brick>.*}. A brick up to 0.5 has no
     * family: {@code io.vidocq.<brick>.*}. The runtime itself and VidocqTools applications give {@code null}.
     */
    static String brickOf(String moduleName) {
        if (!moduleName.startsWith("io.vidocq.")) {
            return null;
        }
        String[] parts = moduleName.split("\\.", -1);
        int brick = switch (parts[2]) {
            case "runtime", "tools" -> parts.length;
            case "jakartaee", "microprofile", "transport" -> 3;
            default -> 2;
        };
        return brick < parts.length ? parts[brick] : null;
    }

    private static void addWithParents(ModuleLayer layer, Set<ModuleLayer> layers) {
        if (layer != null && layers.add(layer)) {
            layer.parents().forEach(parent -> addWithParents(parent, layers));
        }
    }

    private String java(boolean withVendor) {
        return "Java " + javaVersion + (withVendor && javaVendor != null ? " (" + javaVendor + ")" : "");
    }

    private String context(boolean withVendor, String name, boolean withReason, boolean withDebug,
                           boolean withConsole) {
        List<String> parts = new ArrayList<>(5);
        parts.add(java(withVendor));
        String mode = null;
        if (launch != null) {
            mode = withReason ? launch.text() : launch.shortText();
        }
        if (mode != null) {
            parts.add(mode);
        }
        if (withDebug && debug != null) {
            parts.add(debug);
        }
        if (withConsole && devConsole != null) {
            parts.add(devConsole);
        }
        if (name != null) {
            parts.add(appVersion == null ? name : name + " " + appVersion);
        }
        return String.join(" | ", parts);
    }

    private static Map<String, List<String>> anchors() {
        Map<String, List<String>> anchors = new LinkedHashMap<>();
        anchors.put("cassini", List.of("io.vidocq.jakartaee.cassini.spi.bean.BeanProvider"));
        anchors.put("cervantes", List.of("io.vidocq.microprofile.cervantes.api.JwtValidator"));
        anchors.put("champollion", List.of("io.vidocq.jakartaee.champollion.spi.RawJsonKeyWriter"));
        anchors.put("chappe", List.of("io.vidocq.transport.chappe.api.StatusCode"));
        anchors.put("cyrano", List.of("io.vidocq.microprofile.cyrano.spi.Cyrano"));
        anchors.put("dirac", List.of("io.vidocq.microprofile.dirac.api.DiracException"));
        anchors.put("foy", List.of("io.vidocq.jakartaee.foy.spi.session.SessionStore"));
        anchors.put("grimm", List.of("io.vidocq.microprofile.grimm.internal.config.ScanConfig"));
        anchors.put("heisenberg", List.of("io.vidocq.microprofile.heisenberg.api.FaultToleranceException"));
        anchors.put("humboldt", List.of("io.vidocq.microprofile.humboldt.Humboldt"));
        anchors.put("knock", List.of("io.vidocq.microprofile.knock.spi.Knock"));
        anchors.put("mansart", List.of("io.vidocq.jakartaee.mansart.data.core.RepositoryRuntime",
                "io.vidocq.jakartaee.mansart.pool.PoolConfig", "io.vidocq.jakartaee.mansart.transactions.api.MansartTransactions"));
        anchors.put("noether", List.of("io.vidocq.jakartaee.noether.jpa.core.NoetherPersistenceProvider"));
        anchors.put("ravel", List.of("io.vidocq.microprofile.ravel.spi.Ravel"));
        anchors.put("vauban", List.of("io.vidocq.jakartaee.vauban.core.weaving.LoadTimeWeaving"));
        return Collections.unmodifiableMap(anchors);
    }
}
