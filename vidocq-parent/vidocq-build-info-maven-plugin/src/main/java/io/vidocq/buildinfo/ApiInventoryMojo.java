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
package io.vidocq.buildinfo;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.MavenProjectHelper;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.spi.ToolProvider;
import java.util.stream.Collectors;

/**
 * Writes {@code api-inventory.txt}, the inventory of the configuration keys and the Maven plugin parameters that the
 * 1.x compatibility promise freezes (Vidocq/vidocq#288, {@code vidocq-runtime/docs/api-inventory-design.md}), and
 * attaches it to the project it runs on, the build root, classifier {@code api-inventory}, type {@code txt}.
 *
 * <p>The writer is the tool {@value #TOOL} of {@code vidocq-runtime-tooling}, found on the plugin's class path: the
 * build root declares that jar as a dependency of this plugin. The plugin cannot depend on it itself, as every module
 * of the runtime is built with this plugin.
 *
 * <p>It reads the sources of the reactor, not its jars: the build root is built before the bricks, and a release
 * stages what the root carries when the root is built. The description files and the plugin descriptors are written
 * by hand and copied into the jars as they are, but for {@code @project.version@}, which the inventory does not
 * hold. Read are every project of the reactor, those {@code -pl} leaves out too:
 * <ul>
 * <li>the {@code META-INF/vidocq/config-user-keys.properties} of each module the release BOM manages, in a resource
 * directory of the module without a target path;</li>
 * <li>the {@code META-INF/maven/plugin.xml} of each module of packaging {@code maven-plugin} that is deployed (its
 * {@code maven.deploy.skip} is not {@code true}). A published plugin without one in its resources stops the goal,
 * unless {@code unreadPlugins} names it: its descriptor is generated at its own build, too late to be read.</li>
 * </ul>
 */
@Mojo(name = "api-inventory",
      defaultPhase = LifecyclePhase.PACKAGE,
      requiresDependencyResolution = ResolutionScope.NONE,
      threadSafe = true)
public class ApiInventoryMojo extends AbstractMojo {

    /** The name of the writer of the inventory, a {@link ToolProvider} of vidocq-runtime-tooling. */
    static final String TOOL = "vidocq-api-inventory";

    private static final String LOG_PREFIX = "API inventory: ";
    private static final String KEYS = "META-INF/vidocq/config-user-keys.properties";
    private static final String DESCRIPTOR = "META-INF/maven/plugin.xml";

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    MavenSession session;

    /** The file written. */
    @Parameter(defaultValue = "${project.build.directory}/api-inventory.txt", required = true)
    File outputFile;

    /** Attach the file to the project, classifier {@code api-inventory}, type {@code txt}. */
    @Parameter(property = "vidocq.api-inventory.attach", defaultValue = "true")
    boolean attach;

    /** Write nothing. */
    @Parameter(property = "vidocq.api-inventory.skip", defaultValue = "false")
    boolean skip;

    /** The BOM whose managed modules are the published jars, as {@code groupId:artifactId}. */
    @Parameter(defaultValue = "io.vidocq.runtime:vidocq-runtime-bom", required = true)
    String bom;

    /**
     * The published plugins, as {@code groupId:artifactId} separated by commas, whose descriptor is generated by
     * {@code maven-plugin-plugin} at their own build, after the build root: they are named in the log and left out.
     * Any other published plugin without a descriptor in its sources stops the goal.
     */
    @Parameter(defaultValue = "")
    String unreadPlugins;

    /** Injected by Maven: a requirement of the hand-written descriptor, named by this field. */
    MavenProjectHelper projectHelper;

    @Override
    public void execute() throws MojoExecutionException {
        if (skip) {
            getLog().info(LOG_PREFIX + "skipped");
            return;
        }
        List<MavenProject> all = session.getAllProjects();
        run(all == null ? session.getProjects() : all);
    }

    /** Writes the inventory of these projects and attaches it. */
    void run(List<MavenProject> projects) throws MojoExecutionException {
        List<Path> keyDirectories = keyDirectories(projects, managedBy(projects));
        List<Path> descriptors = descriptors(projects);
        List<String> args = new ArrayList<>(List.of("--output", outputFile.getPath()));
        keyDirectories.forEach(directory -> args.addAll(List.of("--keys", directory.toString())));
        descriptors.forEach(descriptor -> args.addAll(List.of("--plugin", descriptor.toString())));
        int keys = keyDirectories.size();
        int plugins = descriptors.size();
        getLog().info(LOG_PREFIX + keys + " key description" + (keys == 1 ? "" : "s") + ", " + plugins
                + " plugin descriptor" + (plugins == 1 ? "" : "s"));
        runTool(args);
        if (attach) {
            projectHelper.attachArtifact(project, "txt", "api-inventory", outputFile);
        }
    }

    /** The resource directory holding the key descriptions of each module the BOM manages that has one. */
    private static List<Path> keyDirectories(List<MavenProject> projects, Set<String> managed) {
        return projects.stream()
                .filter(module -> !"pom".equals(module.getPackaging()) && managed.contains(coordinates(module)))
                .flatMap(module -> resourceDirectoryHolding(module, KEYS).stream())
                .toList();
    }

    /** The descriptor of each deployed plugin; a plugin without one is left out when named, an error otherwise. */
    private List<Path> descriptors(List<MavenProject> projects) throws MojoExecutionException {
        Set<String> unread = Arrays.stream(unreadPlugins == null ? new String[0] : unreadPlugins.split(","))
                .map(String::strip)
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());
        List<Path> descriptors = new ArrayList<>();
        for (MavenProject module : projects) {
            if (!"maven-plugin".equals(module.getPackaging())
                    || "true".equals(module.getProperties().getProperty("maven.deploy.skip"))) {
                continue;
            }
            Optional<Path> resources = resourceDirectoryHolding(module, DESCRIPTOR);
            if (resources.isPresent()) {
                descriptors.add(resources.get().resolve(DESCRIPTOR));
            } else if (unread.contains(coordinates(module))) {
                getLog().warn(LOG_PREFIX + coordinates(module) + " is not in the inventory: its descriptor is"
                        + " generated at its own build, after the build root");
            } else {
                throw new MojoExecutionException(LOG_PREFIX + coordinates(module) + " is published and has no "
                        + DESCRIPTOR + " in its resources: the inventory cannot read its goals (write its"
                        + " descriptor by hand, or name it in unreadPlugins)");
            }
        }
        return descriptors;
    }

    private Set<String> managedBy(List<MavenProject> projects) throws MojoExecutionException {
        MavenProject bomProject = projects.stream()
                .filter(candidate -> bom.equals(coordinates(candidate)))
                .findFirst()
                .orElseThrow(() -> new MojoExecutionException(LOG_PREFIX + bom
                        + " is not in the reactor: it says which jars are published"));
        DependencyManagement management = bomProject.getModel().getDependencyManagement();
        if (management == null) {
            return Set.of();
        }
        return management.getDependencies().stream()
                .map(ApiInventoryMojo::coordinates)
                .collect(Collectors.toSet());
    }

    private void runTool(List<String> args) throws MojoExecutionException {
        ToolProvider tool = ServiceLoader.load(ToolProvider.class, ApiInventoryMojo.class.getClassLoader()).stream()
                .map(ServiceLoader.Provider::get)
                .filter(candidate -> TOOL.equals(candidate.name()))
                .findFirst()
                .orElseThrow(() -> new MojoExecutionException(LOG_PREFIX + "no tool " + TOOL
                        + " on the plugin's class path: declare io.vidocq.runtime:vidocq-runtime-tooling as a"
                        + " dependency of the plugin"));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int code;
        try (PrintWriter outWriter = new PrintWriter(out); PrintWriter errWriter = new PrintWriter(err)) {
            code = tool.run(outWriter, errWriter, args.toArray(String[]::new));
        }
        out.toString().lines().forEach(line -> getLog().info(line));
        err.toString().lines().forEach(line -> getLog().error(line));
        if (code != 0) {
            throw new MojoExecutionException(LOG_PREFIX + TOOL + " failed (exit code " + code + ")"
                    + (err.toString().isBlank() ? "" : ": " + err.toString().lines().findFirst().orElse("")));
        }
    }

    /** The first resource directory of the module, without a target path, that holds the file. */
    private static Optional<Path> resourceDirectoryHolding(MavenProject module, String file) {
        for (Resource resource : module.getBuild().getResources()) {
            if (resource.getTargetPath() == null && resource.getDirectory() != null) {
                Path directory = Path.of(resource.getDirectory());
                if (!directory.isAbsolute()) {
                    directory = module.getBasedir().toPath().resolve(directory);
                }
                if (Files.isRegularFile(directory.resolve(file))) {
                    return Optional.of(directory);
                }
            }
        }
        return Optional.empty();
    }

    private static String coordinates(MavenProject module) {
        return module.getGroupId() + ":" + module.getArtifactId();
    }

    private static String coordinates(Dependency dependency) {
        return dependency.getGroupId() + ":" + dependency.getArtifactId();
    }
}
