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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.transport.chappe.api.Server;
import io.vidocq.jakartaee.foy.internal.LogCapture;
import io.vidocq.jakartaee.foy.internal.TestServerLauncherAccess;
import io.vidocq.jakartaee.foy.internal.container.VidocqServletContext;
import jakarta.servlet.HttpConstraintElement;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletSecurityElement;
import jakarta.servlet.annotation.HttpConstraint;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.annotation.ServletSecurity;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A servlet registered with {@code addServlet} whose instance is a proxy: BUG-20261210-113, the {@code @MultipartConfig}
 * of the class behind a CDI client proxy applies; BUG-20261210-114, an interface proxy, whose annotations nothing can
 * read, is reported unless {@code setServletSecurity} gave it its constraint.
 */
class ProxiedServletDescriptorTest {

    private static final String BOUNDARY = "FOY-PROXY-BOUNDARY";

    private Server server;
    private Deployment deployment;
    private int port;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
        if (server != null) server.stop();
    }

    /** Counts the parts of a multipart POST, files of at most 8 bytes. */
    @MultipartConfig(maxFileSize = 8)
    public static class Upload extends HttpServlet {
        @Override
        protected void doPost(HttpServletRequest q, HttpServletResponse r) throws IOException, ServletException {
            r.getWriter().write(String.valueOf(q.getParts().size()));
        }
    }

    /** What a CDI container hands out for {@link Upload}: a subclass that declares nothing, as a client proxy. */
    public static final class UploadProxy extends Upload {
    }

    /** A subclass with a multipart configuration of its own, which wins over its superclass's. */
    @MultipartConfig(maxFileSize = 4)
    public static class SmallUpload extends Upload {
    }

    /** Answers {@code secret}, to nobody: its own constraint denies every request. */
    @ServletSecurity(@HttpConstraint(ServletSecurity.EmptyRoleSemantic.DENY))
    public static class Guarded extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            r.getWriter().write("secret");
        }
    }

    /**
     * Creates every class reflectively, an {@link Upload} as an {@link UploadProxy}, and names {@link Upload} as the
     * class behind that proxy, as {@link CdiComponentFactory} does for a client proxy.
     */
    private static final class ProxyingFactory implements ComponentFactory {
        private final ComponentFactory reflective = ComponentFactory.reflective(getClass().getClassLoader());

        @Override
        public Class<?> load(String className) throws ClassNotFoundException, ServletException {
            return reflective.load(className);
        }

        @Override
        public <T> T newInstance(Class<T> type) throws ServletException {
            return type == Upload.class ? type.cast(new UploadProxy()) : reflective.newInstance(type);
        }

        @Override
        public Class<?> componentClass(Class<?> runtime) {
            return runtime == UploadProxy.class ? Upload.class : runtime;
        }
    }

    private void deploy(ServletContainerInitializer sci) {
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/").initializer(sci).build(),
                DeployOptions.defaults(getClass().getClassLoader()).withComponentFactory(new ProxyingFactory()));
        var started = TestServerLauncherAccess.start(deployment.handler());
        server = started.server();
        port = started.port();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** A multipart POST of one file holding {@code content}. */
    private HttpResponse<String> upload(String path, String content) throws Exception {
        String body = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"f.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + content + "\r\n--" + BOUNDARY + "--\r\n";
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                        .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private long maxFileSize(String servlet) {
        var config = ((VidocqServletContext) deployment.servletContext()).multipartConfig(servlet);
        assertNotNull(config, () -> servlet + " has no multipart configuration");
        return config.getMaxFileSize();
    }

    @Test
    void theMultipartConfigOfTheClassBehindAProxyApplies() throws Exception {
        deploy((classes, ctx) -> {
            ctx.addServlet("instance", ctx.createServlet(Upload.class)).addMapping("/instance");
            ctx.addServlet("byClass", Upload.class).addMapping("/byClass");
            ctx.addServlet("byName", Upload.class.getName()).addMapping("/byName");
        });

        for (String servlet : List.of("instance", "byClass", "byName")) {
            assertEquals(8, maxFileSize(servlet), servlet);
            var accepted = upload("/" + servlet, "1234");
            assertEquals(200, accepted.statusCode(), () -> servlet + ": " + accepted.body());
            assertEquals("1", accepted.body(), servlet);
            assertTrue(upload("/" + servlet, "123456789").statusCode() >= 400, servlet + ": the limit applies");
        }
    }

    @Test
    void aMultipartConfigTheInstancesClassDeclaresWins() throws Exception {
        deploy((classes, ctx) -> ctx.addServlet("small", ctx.createServlet(SmallUpload.class)).addMapping("/small"));

        assertEquals(4, maxFileSize("small"));
        assertEquals("1", upload("/small", "123").body());
    }

    @Test
    void anInterfaceProxyWithoutAConstraintIsReported() throws Exception {
        var deny = new ServletSecurityElement(new HttpConstraintElement(ServletSecurity.EmptyRoleSemantic.DENY));
        try (var log = LogCapture.of(WebAppDeployer.class.getName())) {
            deploy((classes, ctx) -> {
                ctx.addServlet("proxied", interfaceProxyOf(new Guarded())).addMapping("/proxied");
                var covered = ctx.addServlet("covered", interfaceProxyOf(new Guarded()));
                covered.addMapping("/covered");
                covered.setServletSecurity(deny);
                ctx.addServlet("plain", new Guarded()).addMapping("/plain");
            });
            var warnings = log.warnings();
            assertTrue(warnings.stream().anyMatch(w -> w.contains("proxied") && w.contains("java.lang.reflect.Proxy")
                    && w.contains("setServletSecurity")), warnings::toString);
            assertTrue(warnings.stream().noneMatch(w -> w.contains("covered") || w.contains("plain")),
                    warnings::toString);
        }
        assertEquals(403, get("/covered").statusCode());
        assertEquals(403, get("/plain").statusCode());
        // The constraint of the object behind the proxy cannot be read: the warning is all Foy can do.
        assertEquals("secret", get("/proxied").body());
    }

    /** A {@code java.lang.reflect.Proxy} that implements {@code Servlet} alone and calls {@code target}. */
    private static Servlet interfaceProxyOf(Servlet target) {
        return (Servlet) Proxy.newProxyInstance(Servlet.class.getClassLoader(), new Class<?>[]{Servlet.class},
                (proxy, method, args) -> {
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
