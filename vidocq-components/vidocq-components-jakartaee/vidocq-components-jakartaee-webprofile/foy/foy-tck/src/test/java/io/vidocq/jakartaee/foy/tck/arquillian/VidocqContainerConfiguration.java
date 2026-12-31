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
package io.vidocq.jakartaee.foy.tck.arquillian;

import org.jboss.arquillian.container.spi.ConfigurationException;
import org.jboss.arquillian.container.spi.client.container.ContainerConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Configuration of Arquillian for the Vidocq-Servlet-Chappe container.
 *
 * <p>No properties are required at this time — the container allocates a port
 * dynamically free. Host may be overloaded via {@code arquillian.xml}.</p>
 *
 * <p>{@code tls=true} serves over TLS with the stores the {@code tck-official} profile generates in
 * the directory named by the {@code foy.tck.tls.dir} system property ({@link #TLS_DIR}).</p>
 *
 * <p>{@code isolated=true} gives each war a class loader of its own ({@link WarClassLoader}); by default its classes are
 * the ones of the test class path. {@code initializers} names, separated by commas, the
 * {@code ServletContainerInitializer}s the container adds to every war, as a server does for the specifications it
 * brings.</p>
 *
 * <p>{@code expectedRefusal} names an exception class: a war whose deployment fails because of one is left out, as a
 * server leaves out an application that does not start, and its test goes on (the negative deployment tests of the
 * WebSocket TCK then check that nothing answers). Any other failure still fails the test.</p>
 */
public class VidocqContainerConfiguration implements ContainerConfiguration {

    /** The system property naming the directory of the build-generated TLS stores. */
    public static final String TLS_DIR = "foy.tck.tls.dir";

    private String host = "127.0.0.1";
    private boolean tls;
    private boolean isolated;
    private String initializers = "";
    private String expectedRefusal = "";

    @Override
    public void validate() throws ConfigurationException {
        if (host == null || host.isBlank()) {
            throw new ConfigurationException("host must not be blank");
        }
        if (tls && tlsDir() == null) {
            throw new ConfigurationException("tls=true needs -D" + TLS_DIR + " (run with -Ptck,tck-official)");
        }
    }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public boolean isTls() { return tls; }
    public void setTls(boolean tls) { this.tls = tls; }

    public boolean isIsolated() { return isolated; }
    public void setIsolated(boolean isolated) { this.isolated = isolated; }

    public String getInitializers() { return initializers; }
    public void setInitializers(String initializers) { this.initializers = initializers; }

    public String getExpectedRefusal() { return expectedRefusal; }
    public void setExpectedRefusal(String expectedRefusal) { this.expectedRefusal = expectedRefusal; }

    /** Whether {@code failure} comes from the exception {@link #getExpectedRefusal} names. */
    boolean isExpectedRefusal(Throwable failure) {
        return Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
                .anyMatch(cause -> cause.getClass().getName().equals(expectedRefusal));
    }

    /** The class names of {@link #getInitializers}. */
    List<String> initializerNames() {
        return Stream.of(initializers.split(",", -1)).map(String::strip).filter(name -> !name.isEmpty()).toList();
    }

    /** The directory of the TLS stores, or {@code null} when {@link #TLS_DIR} names no directory. */
    static Path tlsDir() {
        String dir = System.getProperty(TLS_DIR);
        if (dir == null || dir.isBlank()) return null;
        Path path = Path.of(dir);
        return Files.isDirectory(path) ? path : null;
    }
}
