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
package io.vidocq.jakartaee.foy.cdi.vauban;

import io.vidocq.jakartaee.foy.cdi.vauban.TestApps.ProcessorPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.boot;
import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.deploy;
import static io.vidocq.jakartaee.foy.cdi.vauban.TestApps.withTccl;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-20261210-113: the {@code @MultipartConfig} of a servlet bean applies through its client proxy. */
@DisplayName("the @MultipartConfig of a servlet bean survives its client proxy")
class MultipartConfigThroughCdiTest {

    private static final String BOUNDARY = "FOY-CDI-BOUNDARY";

    private static final String WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <listener><listener-class>up.app.Registrar</listener-class></listener>
            </web-app>
            """;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("created, injected or registered by class, the proxied servlet reads its parts within its limits")
    void aProxiedServletKeepsItsMultipartConfig() throws Exception {
        var result = TestApps.compile(tempDir, ProcessorPath.CLASS_PATH, List.of(), """
                package up.app;

                @jakarta.enterprise.context.ApplicationScoped
                @jakarta.servlet.annotation.MultipartConfig(maxFileSize = 8)
                public class Upload extends jakarta.servlet.http.HttpServlet {
                    @Override
                    protected void doPost(jakarta.servlet.http.HttpServletRequest q,
                            jakarta.servlet.http.HttpServletResponse r)
                            throws java.io.IOException, jakarta.servlet.ServletException {
                        r.getWriter().write(String.valueOf(q.getParts().size()));
                    }
                }
                """, """
                package up.app;

                @jakarta.enterprise.context.Dependent
                public class Registrar implements jakarta.servlet.ServletContextListener {
                    @jakarta.inject.Inject
                    Upload injected;

                    @Override
                    public void contextInitialized(jakarta.servlet.ServletContextEvent e) {
                        var context = e.getServletContext();
                        try {
                            Upload created = context.createServlet(Upload.class);
                            if (created.getClass() == Upload.class || injected.getClass() == Upload.class) {
                                throw new IllegalStateException("expected client proxies");
                            }
                            context.addServlet("created", created).addMapping("/created");
                            context.addServlet("injected", injected).addMapping("/injected");
                            context.addServlet("byClass", Upload.class).addMapping("/byClass");
                        } catch (jakarta.servlet.ServletException x) {
                            throw new IllegalStateException(x);
                        }
                    }
                }
                """);
        assertTrue(result.success(), result::messages);
        Files.createDirectories(result.classes().resolve("WEB-INF"));
        Files.writeString(result.classes().resolve("WEB-INF/web.xml"), WEB_XML);

        try (var loader = result.loader();
             var container = withTccl(loader, () -> boot(loader));
             var app = deploy(container, loader, "/")) {
            assertAll(List.of("/created", "/injected", "/byClass").stream().map(path -> () -> {
                assertEquals("1", upload(app, path, "1234").body(), path);
                assertTrue(upload(app, path, "123456789").statusCode() >= 400, path + ": the limit applies");
            }));
        }
    }

    /**
     * BUG-20261210-153: a subclass of the servlet bean that the application wrote and that is no bean declares no
     * {@code @MultipartConfig}: registered as an instance, it reads no parts. It took its bean superclass's
     * configuration, as Foy told it from a client proxy by walking up to the nearest bean class; Vauban's adapter now
     * names the classes Vauban generated.
     */
    @Test
    @DisplayName("an application subclass that is no bean does not take the @MultipartConfig of its bean superclass")
    void anApplicationSubclassThatIsNoBeanKeepsItsOwnConfiguration() throws Exception {
        var result = TestApps.compile(tempDir, ProcessorPath.CLASS_PATH, List.of(), """
                package up.app;

                @jakarta.enterprise.context.ApplicationScoped
                @jakarta.servlet.annotation.MultipartConfig(maxFileSize = 8)
                public class Upload extends jakarta.servlet.http.HttpServlet {
                    @Override
                    protected void doPost(jakarta.servlet.http.HttpServletRequest q,
                            jakarta.servlet.http.HttpServletResponse r)
                            throws java.io.IOException, jakarta.servlet.ServletException {
                        r.getWriter().write(String.valueOf(q.getParts().size()));
                    }
                }
                """, """
                package up.app;

                @jakarta.enterprise.inject.Vetoed
                public class Plain extends Upload {
                }
                """, """
                package up.app;

                @jakarta.enterprise.context.Dependent
                public class Registrar implements jakarta.servlet.ServletContextListener {
                    @jakarta.inject.Inject
                    Upload injected;

                    @Override
                    public void contextInitialized(jakarta.servlet.ServletContextEvent e) {
                        var context = e.getServletContext();
                        context.addServlet("plain", new Plain()).addMapping("/plain");
                        context.addServlet("injected", injected).addMapping("/injected");
                    }
                }
                """);
        assertTrue(result.success(), result::messages);
        Files.createDirectories(result.classes().resolve("WEB-INF"));
        Files.writeString(result.classes().resolve("WEB-INF/web.xml"), WEB_XML);

        try (var loader = result.loader();
             var container = withTccl(loader, () -> boot(loader));
             var app = deploy(container, loader, "/")) {
            assertEquals("1", upload(app, "/injected", "1234").body(), "the proxy still stands for its bean class");
            assertEquals(500, upload(app, "/plain", "1234").statusCode(),
                    "no @MultipartConfig of its own: getParts() fails");
        }
    }

    private static HttpResponse<String> upload(TestApps.Deployed app, String path, String content) throws Exception {
        String body = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"f.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + content + "\r\n--" + BOUNDARY + "--\r\n";
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(app.uri(path))
                        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                        .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
