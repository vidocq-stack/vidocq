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

import io.vidocq.runtime.core.TestApplicationLayer;
import io.vidocq.runtime.core.VidocqBootstrap;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The applications of the in-process {@code @VidocqTest} classes of a test session, one running at a time: a class
 * of another configuration stops the running one first. A start that fails is remembered, and every class of its
 * configuration fails with it.
 */
final class InProcessApplications {

    static final String PORT_FILE = "vidocq.chappe.listener.default.port-file";

    private static final Object LOCK = new Object();
    private static TestLayerFacade facade;
    private static Running running;
    private static final Map<TestConfiguration, RuntimeException> FAILED_STARTS = new HashMap<>();

    private InProcessApplications() {
    }

    /** What runs: the configuration, its layer and boot, its log, and the application the parameters get. */
    record Running(TestConfiguration configuration, TestApplicationLayer layer, VidocqBootstrap bootstrap,
                   LogCapture log, VidocqApplication application, Path portFile) {
    }

    /** The façade of the session that opens. */
    static void open(TestLayerFacade sessionFacade) {
        synchronized (LOCK) {
            facade = sessionFacade;
        }
    }

    /** Stops the running application and closes the layers: the session is over. */
    static void close() {
        synchronized (LOCK) {
            stopRunning();
            FAILED_STARTS.clear();
            if (facade != null) {
                facade.close();
                facade = null;
            }
        }
    }

    /** The application of {@code testClass}'s configuration, started when it does not run yet. */
    static Running ensure(Class<?> testClass) {
        synchronized (LOCK) {
            String name = testClass.getName();
            if (facade == null) {
                throw new IllegalStateException(name + " is a @VidocqTest class, but the session listener of"
                        + " vidocq-runtime-junit did not run: it boots the application in the test JVM. Run the tests"
                        + " on the JUnit Platform launcher (junit-platform-launcher on the test class path), as Maven"
                        + " Surefire and IntelliJ IDEA do, or use @VidocqIntegrationTest.");
            }
            Optional<TestConfiguration> configuration = facade.configurationOf(testClass.getClassLoader());
            if (configuration.isEmpty()) {
                throw outsideTheLayer(testClass);
            }
            TestConfiguration wanted = configuration.get();
            if (running != null && running.configuration().equals(wanted)) {
                return running;
            }
            RuntimeException failed = FAILED_STARTS.get(wanted);
            if (failed != null) {
                throw new IllegalStateException("The application of " + name + " failed to start, with the"
                        + " properties " + wanted.properties() + ": " + failed, failed);
            }
            stopRunning();
            running = start(wanted, facade.layerOf(wanted).orElseThrow(), facade.directoryOf(wanted));
            return running;
        }
    }

    private static IllegalStateException outsideTheLayer(Class<?> testClass) {
        String name = testClass.getName();
        Optional<RuntimeException> failure = TestConfiguration.of(name, testClass.getClassLoader())
                .flatMap(facade::failureOf);
        if (failure.isPresent()) {
            return new IllegalStateException("The application layer of " + name + " could not be created: "
                    + failure.get().getMessage(), failure.get());
        }
        return new IllegalStateException(name + " was loaded by " + testClass.getClassLoader()
                + ", outside the application layer: the runner gave JUnit the class instead of its name. Run it"
                + " from Maven Surefire or IntelliJ IDEA, or use @VidocqIntegrationTest.");
    }

    private static Running start(TestConfiguration configuration, TestApplicationLayer layer, Path directory) {
        TestConfiguration.checkInProcess(configuration.properties());
        Path portFile;
        try {
            // under the build directory, not the shared temporary directory of the system
            Files.createDirectories(directory);
            portFile = Files.createTempFile(directory, "application-", ".port");
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the port file of the application", e);
        }
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vidocq.launch.mode", "test");
        properties.put("vidocq.chappe.listener.default.host", "127.0.0.1");
        properties.put("vidocq.chappe.listener.default.port", "0");
        properties.put(PORT_FILE, portFile.toString());
        properties.putAll(configuration.asMap());
        layer.activate();
        LogCapture log = LogCapture.start();
        try {
            VidocqBootstrap bootstrap = VidocqBootstrap.create().properties(properties).configure().start();
            URI url = url(portFile);
            Running started = new Running(configuration, layer, bootstrap, log, null, portFile);
            VidocqApplication application = VidocqApplication.inProcess(url, log::text,
                    () -> isRunning(started));
            return new Running(configuration, layer, bootstrap, log, application, portFile);
        } catch (RuntimeException | LinkageError e) {
            log.close();
            layer.deactivate();
            delete(portFile);
            RuntimeException failure = e instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException(e.toString(), e);
            FAILED_STARTS.put(configuration, failure);
            throw failure;
        }
    }

    private static boolean isRunning(Running started) {
        synchronized (LOCK) {
            return running != null && running.bootstrap() == started.bootstrap();
        }
    }

    /** The URL of the {@code default} listener, from the port file it wrote; {@code null} without one. */
    private static URI url(Path portFile) {
        try {
            String port = Files.readString(portFile).strip();
            return port.isEmpty() ? null : URI.create("http://127.0.0.1:" + Integer.parseInt(port));
        } catch (IOException | NumberFormatException _) {
            return null;
        }
    }

    private static void stopRunning() {
        Running stopping = running;
        running = null;
        if (stopping == null) {
            return;
        }
        try {
            stopping.bootstrap().shutdown();
        } finally {
            stopping.application().release();
            stopping.log().close();
            stopping.layer().deactivate();
            delete(stopping.portFile());
        }
    }

    /**
     * The test instance: the container's bean for {@code testClass}, which the Vauban processor generated as it
     * compiled the tests.
     */
    static Object instance(Class<?> testClass) {
        Instance<?> instance = CDI.current().select(testClass);
        if (instance.isUnsatisfied()) {
            throw new IllegalStateException(testClass.getName() + " is not a bean of the application: compile the"
                    + " tests with the Vauban processor, as vidocq-runtime-parent does, and do not veto the class; an"
                    + " annotation of your own that carries @VidocqTest is a @Stereotype too; or use"
                    + " @VidocqIntegrationTest.");
        }
        return instance.get();
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException _) {
            // left in the temporary directory, where it harms nothing
        }
    }
}
