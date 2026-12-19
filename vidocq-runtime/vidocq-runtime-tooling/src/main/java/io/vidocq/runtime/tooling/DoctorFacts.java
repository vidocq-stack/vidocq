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
package io.vidocq.runtime.tooling;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

/**
 * Gathers the {@link DoctorContext} of a project: the running JDK, {@code JAVA_HOME}, the Maven wrapper, the pom,
 * {@code vidocq.properties} and the extensions. {@code vidocq doctor} and {@code vidocq:doctor} both gather it here,
 * so they diagnose the same facts (Vidocq/vidocq#314); only how each finds the extensions differs.
 */
public final class DoctorFacts {

    /** Enough for a program of this machine to accept; a closed port refuses at once. */
    private static final int LOOPBACK_CONNECT_MILLIS = 500;

    /** The runtime, which starts an application: an application without it on its class path does not start. */
    public static final ExtensionCoordinate RUNTIME_CORE = ApplicationDoctor.CORE;

    private DoctorFacts() {}

    /**
     * How many extensions the project runs with, or why they could not be found.
     *
     * @param count     the {@code VidocqExtension} providers on the runtime class path, transitive ones included
     * @param error     why the dependencies could not be resolved, or {@code null}
     * @param classPath the jars, or directories of classes, the count came from, as far as the tool knows them;
     *                  {@link KeyDoctor#read} looks there for the descriptions of the configuration keys. Empty
     *                  when it is not known
     * @param runtimeCore whether {@code vidocq-runtime-core} is on the runtime class path, through another dependency
     *                  for one; false when it is not known
     * @param configImplementation whether an extension on the runtime class path implements MicroProfile Config
     *                  ({@link ExtensionJars#implementsConfig}), through another dependency for one; false when it is
     *                  not known
     */
    public record Extensions(int count, String error, List<Path> classPath, boolean runtimeCore,
                             boolean configImplementation) {

        public Extensions {
            classPath = List.copyOf(classPath);
        }

        public static Extensions found(int count) {
            return found(count, List.of());
        }

        public static Extensions found(int count, List<Path> classPath) {
            return found(count, classPath, false);
        }

        public static Extensions found(int count, List<Path> classPath, boolean runtimeCore) {
            return found(count, classPath, runtimeCore, false);
        }

        public static Extensions found(int count, List<Path> classPath, boolean runtimeCore,
                                       boolean configImplementation) {
            return new Extensions(count, null, classPath, runtimeCore, configImplementation);
        }

        public static Extensions failed(String error) {
            return new Extensions(0, error, List.of(), false, false);
        }
    }

    /**
     * The facts about the project in {@code projectDir}, {@code javaHome} being the {@code JAVA_HOME} the tool sees
     * (null when unset). {@code extensions} runs only for a Vidocq project, as it may be slow.
     */
    public static DoctorContext gather(Path projectDir, String javaHome, Supplier<Extensions> extensions) {
        Path pom = projectDir.resolve("pom.xml");
        boolean pomPresent = Files.isRegularFile(pom);
        Path config = ConfigFile.locate(projectDir, Files::isRegularFile).orElse(null);
        boolean vidocqProject = pomPresent && referencesVidocq(pom);
        Extensions found = vidocqProject ? extensions.get() : Extensions.found(0);
        return new DoctorContext(
                Runtime.version().feature(),
                System.getProperty("java.version"),
                Diagnostics.MINIMUM_JAVA_VERSION,
                javaHome,
                javaHome != null && Files.isDirectory(Path.of(javaHome)),
                hasMavenWrapper(projectDir),
                pomPresent,
                vidocqProject,
                found.count(),
                config != null,
                config == null ? List.of() : configKeys(config),
                found.error(),
                ConfigFile.unread(projectDir, Files::isRegularFile).isPresent());
    }

    private static boolean referencesVidocq(Path pom) {
        try {
            return Files.readString(pom).contains("io.vidocq.runtime");
        } catch (IOException _) {
            return false;
        }
    }

    private static List<String> configKeys(Path config) {
        try {
            return List.copyOf(PropertiesText.entries(ConfigFileText.read(config)).keySet());
        } catch (IOException _) {
            return List.of();
        }
    }

    /**
     * Whether nothing listens on {@code port}, neither on every interface, as the HTTP listener binds it by default, nor
     * on a loopback address alone, where {@code localhost} would reach the other program: what {@link ProjectDoctor#read}
     * asks of {@code vidocq doctor} and {@code vidocq:doctor}.
     */
    public static boolean portFree(int port) {
        return bindable(new InetSocketAddress(port)) && loopbackAddresses().stream()
                .map(address -> new InetSocketAddress(address, port))
                .allMatch(address -> bindable(address) && !answers(address));
    }

    /**
     * Binds as the HTTP listener does, with the platform's own {@code SO_REUSEADDR}: set on Unix, where the connections
     * an application closed when it stopped (TIME_WAIT) do not hold its port (BUG-20261205-22).
     */
    private static boolean bindable(InetSocketAddress address) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(address);
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    /** A bind is not enough on macOS: it succeeds next to a program that listens on every IPv4 address. */
    private static boolean answers(InetSocketAddress address) {
        // Asks whether somebody listens on this machine: no data goes through it.
        try (Socket socket = new Socket()) { // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket
            socket.connect(address, LOOPBACK_CONNECT_MILLIS);
            return true;
        } catch (IOException _) {
            return false;
        }
    }

    private static List<InetAddress> loopbackAddresses() {
        try {
            return NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses)
                    .filter(InetAddress::isLoopbackAddress).toList();
        } catch (SocketException _) {
            return List.of();
        }
    }

    /** Whether the project of {@code start} (its directory or the top of its reactor) holds a Maven wrapper. */
    private static boolean hasMavenWrapper(Path start) {
        return MavenWrapper.find(start, "mvnw") != null || MavenWrapper.find(start, "mvnw.cmd") != null;
    }
}
