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
import java.util.Objects;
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
    /** The façade of the last session that closed, with its layers: the next session over the same parent takes it. */
    private static TestLayerFacade retained;
    /** The façade {@link EarlyTestLayer} installed before the first session, until that session takes it. */
    private static TestLayerFacade early;
    private static Running running;
    private static final Map<TestConfiguration, RuntimeException> FAILED_STARTS = new HashMap<>();

    private InProcessApplications() {
    }

    /** What runs: the configuration, its layer and boot, its log, and the application the parameters get. */
    record Running(TestConfiguration configuration, TestApplicationLayer layer, VidocqBootstrap bootstrap,
                   LogCapture log, VidocqApplication application, Path portFile) {
    }

    /**
     * The façade of the session that opens, over {@code parent}: the one of the session before it when that one had
     * the same parent. A runner may execute in a session the test classes it discovered in an earlier one: Eclipse's
     * calls {@code discover} then {@code execute} on a launcher of {@code LauncherFactory.create()}, which opens a
     * session for each call, so a class comes from the layer of the discovery's session (BUG-20261222-22).
     *
     * <p>{@code context} is the context class loader the session opens with. When it is the façade of
     * {@link EarlyTestLayer}, the session takes that façade, its parent becomes the context class loader again, and
     * that parent is the session's (BUG-20261223-50).</p>
     */
    static TestLayerFacade open(ClassLoader context) {
        synchronized (LOCK) {
            ClassLoader parent = early == null ? context : takeEarly(context);
            if (retained != null && Objects.equals(retained.getParent(), parent)) {
                facade = retained;
            } else {
                if (retained != null) {
                    retained.close();
                }
                facade = new TestLayerFacade(parent);
            }
            retained = null;
            return facade;
        }
    }

    /**
     * Makes a façade over {@code parent} the context class loader of the calling thread before any launcher session
     * opens, discovering from now on: a runner that loads a {@code @VidocqTest} class through the context class loader
     * before the session, as IntelliJ IDEA's <em>Rerun Failed Tests</em> does, gets the class of its layer
     * (BUG-20261223-50). The first session takes the façade and ends that discovery ({@link #open}). Nothing happens
     * during a session, or when a façade is installed already.
     *
     * @return the façade installed, or {@code null} when nothing was
     */
    static TestLayerFacade installEarly(ClassLoader parent) {
        synchronized (LOCK) {
            if (facade != null || early != null) {
                return null;
            }
            early = new TestLayerFacade(parent);
            early.discoveryStarted();
            Thread.currentThread().setContextClassLoader(early);
            return early;
        }
    }

    /**
     * The first session takes the early façade: its discovery ends, and the session's own discoveries take over. The
     * classes it gave out belong to its layers, which the session keeps when it opens over the same parent.
     *
     * @return the parent of the session: the one of the early façade when that façade is {@code context}
     */
    private static ClassLoader takeEarly(ClassLoader context) {
        TestLayerFacade taken = early;
        early = null;
        taken.discoveryFinished();
        if (retained != null && retained != taken) {
            retained.close();
        }
        retained = taken;
        if (context != taken) {
            return context;
        }
        Thread.currentThread().setContextClassLoader(taken.getParent());
        return taken.getParent();
    }

    /**
     * A launcher of the session starts discovering test classes: until it finishes, the façade is the context class
     * loader, so that JUnit loads a {@code @VidocqTest} class from its layer. Inside a running {@code @VidocqTest}
     * class, whose layer is the context class loader, nothing changes.
     */
    static void discoveryStarted() {
        synchronized (LOCK) {
            if (facade != null) {
                facade.discoveryStarted();
                Thread thread = Thread.currentThread();
                if (Objects.equals(thread.getContextClassLoader(), facade.getParent())) {
                    thread.setContextClassLoader(facade);
                }
            }
        }
    }

    /**
     * A launcher of the session finished discovering: the context class loader is the session's again. The JVM
     * remembers each class the façade gave out, layer copies included, and gives it again to whoever loads that name
     * through the façade: a test without the annotation that boots Vidocq would get them (BUG-20261223-42).
     */
    static void discoveryFinished() {
        synchronized (LOCK) {
            if (facade != null) {
                facade.discoveryFinished();
                Thread thread = Thread.currentThread();
                if (thread.getContextClassLoader() == facade) {
                    thread.setContextClassLoader(facade.getParent());
                }
            }
        }
    }

    /**
     * Stops the running application: the session is over. Its layers stay, for a later session that runs the classes
     * this one loaded; the next session over another parent closes them.
     */
    static void close() {
        synchronized (LOCK) {
            try {
                stopRunning();
            } finally {
                FAILED_STARTS.clear();
                if (facade != null) {
                    retained = facade;
                    facade = null;
                }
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
                Thread.currentThread().setContextClassLoader(running.layer().loader());
                return running;
            }
            RuntimeException failed = FAILED_STARTS.get(wanted);
            if (failed != null) {
                throw new IllegalStateException("The application of " + name + " failed to start, with the"
                        + " properties " + wanted.properties() + ": " + failed, failed);
            }
            try {
                stopRunning();
            } catch (RuntimeException e) {
                // the previous application's stop failure is its own, not the next class's
                // a logger asked for here, not in a static field: EarlyTestLayer loads this class in an agent's
                // premain, before the application configures java.util.logging
                System.getLogger(InProcessApplications.class.getName()).log(System.Logger.Level.WARNING,
                        "The application of the previous configuration failed to stop: " + e, e);
            }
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
        if (TestLayerFacade.neverInALayer(name)) {
            return new IllegalStateException(name + " is in a package that is never loaded from an application layer"
                    + " (java., javax., jdk., sun., com.sun., org.junit., org.opentest4j., org.apiguardian.,"
                    + " io.vidocq.runtime.junit.): move the test class to a package of the application.");
        }
        if (!loadedBy(testClass, facade.getParent())) {
            return new IllegalStateException(name + " was loaded by " + testClass.getClassLoader()
                    + ", an application layer of another launcher session than this one, over another class path."
                    + " Run the class in a session of its own, or use @VidocqIntegrationTest.");
        }
        return new IllegalStateException(name + " was loaded by " + testClass.getClassLoader()
                + ", outside the application layer: the runner loaded the class before JUnit's discovery, or gave"
                + " JUnit the class instead of its name. IntelliJ IDEA's Rerun Failed Tests does so on JUnit 6"
                + " (BUG-20261223-50): run the class or its package instead, use a Vidocq IntelliJ plugin whose test"
                + " agent calls " + EarlyTestLayer.class.getName() + ".install(), or use @VidocqIntegrationTest.");
    }

    /** Whether {@code testClass} comes from {@code loader} or one of its parents. */
    private static boolean loadedBy(Class<?> testClass, ClassLoader loader) {
        ClassLoader own = testClass.getClassLoader();
        for (ClassLoader current = loader; current != null; current = current.getParent()) {
            if (current.equals(own)) {
                return true;
            }
        }
        return own == null;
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
        // @InjectMock puts its mocks behind the client proxies; a test configuration may still say false.
        properties.put(VidocqBootstrap.INSTANCE_OVERRIDES, "true");
        properties.putAll(configuration.asMap());
        String host = properties.get("vidocq.chappe.listener.default.host").strip();
        layer.activate();
        // create() puts Vidocq's console handler over the JDK default only while the root logger has that default
        // alone: the capture comes after it, or the application logs in the JDK format (BUG-20261222-01).
        VidocqBootstrap created = VidocqBootstrap.create();
        LogCapture log = LogCapture.start();
        try {
            VidocqBootstrap bootstrap = created.properties(properties).configure().start();
            URI url = url(portFile, host);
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
    private static URI url(Path portFile, String host) {
        try {
            String port = Files.readString(portFile).strip();
            return port.isEmpty() ? null : baseUrl(host, Integer.parseInt(port));
        } catch (IOException | NumberFormatException _) {
            return null;
        }
    }

    /**
     * The URL of a listener bound to {@code host}: an IPv6 address is bracketed, and a wildcard address is reached on
     * the loopback.
     */
    static URI baseUrl(String host, int port) {
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (bare.isEmpty() || "0.0.0.0".equals(bare) || "::".equals(bare)) {
            bare = "127.0.0.1";
        }
        return URI.create("http://" + (bare.contains(":") ? "[" + bare + "]" : bare) + ":" + port);
    }

    /**
     * After a test class: the context class loader of the session, which the next class, plain or not, starts with:
     * the one of before the session, not the façade (BUG-20261223-42).
     */
    static void afterClass() {
        synchronized (LOCK) {
            if (facade != null) {
                Thread.currentThread().setContextClassLoader(facade.getParent());
            }
        }
    }

    /** After a test: the instance is destroyed, so are its dependent objects, and its {@code @PreDestroy} runs. */
    static void destroy(Class<?> testClass, Object instance) {
        synchronized (LOCK) {
            if (running != null) {
                destroyAs(testClass, instance);
            }
        }
    }

    private static <T> void destroyAs(Class<T> testClass, Object instance) {
        CDI.current().select(testClass).destroy(testClass.cast(instance));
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
            if (testClass.isMemberClass() && !java.lang.reflect.Modifier.isStatic(testClass.getModifiers())) {
                throw new IllegalStateException(testClass.getName() + " is a @Nested class, and a @Nested class is not"
                        + " a bean of the application: keep @VidocqTest tests flat, or use @VidocqIntegrationTest.");
            }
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
