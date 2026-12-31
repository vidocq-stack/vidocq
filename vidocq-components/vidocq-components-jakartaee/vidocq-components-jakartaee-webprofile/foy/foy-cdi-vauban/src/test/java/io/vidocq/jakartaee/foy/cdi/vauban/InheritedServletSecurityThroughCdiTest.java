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
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A servlet bean whose superclass carries {@code @ServletSecurity} stays protected when the instance
 * Foy receives is a Vauban client proxy (Servlet 6.1 section 13.4.1).
 */
@DisplayName("the inherited @ServletSecurity of a servlet bean survives its client proxy")
class InheritedServletSecurityThroughCdiTest {

    private static final String WEB_XML = """
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.1">
              <listener><listener-class>sec.app.Registrar</listener-class></listener>
              <servlet><servlet-name>declared</servlet-name><servlet-class>sec.app.Report</servlet-class></servlet>
              <servlet-mapping><servlet-name>declared</servlet-name><url-pattern>/declared</url-pattern></servlet-mapping>
            </web-app>
            """;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("declared in web.xml or registered as the proxy instance, the servlet refuses an anonymous request")
    void aProxiedServletKeepsTheInheritedConstraint() throws Exception {
        var result = TestApps.compile(tempDir, ProcessorPath.CLASS_PATH, List.of(), """
                package sec.app;

                @jakarta.servlet.annotation.ServletSecurity(
                        @jakarta.servlet.annotation.HttpConstraint(rolesAllowed = "admin"))
                public abstract class SecuredBase extends jakarta.servlet.http.HttpServlet {
                    @Override
                    protected void doGet(jakarta.servlet.http.HttpServletRequest q,
                            jakarta.servlet.http.HttpServletResponse r) throws java.io.IOException {
                        r.getWriter().write("secret");
                    }
                }
                """, """
                package sec.app;

                @jakarta.enterprise.context.ApplicationScoped
                public class Report extends SecuredBase {
                }
                """, """
                package sec.app;

                public class Registrar implements jakarta.servlet.ServletContextListener {
                    @Override
                    public void contextInitialized(jakarta.servlet.ServletContextEvent e) {
                        var context = e.getServletContext();
                        try {
                            Report proxy = context.createServlet(Report.class);
                            if (proxy.getClass() == Report.class) {
                                throw new IllegalStateException("expected a client proxy");
                            }
                            context.addServlet("proxied", proxy).addMapping("/proxied");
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
            assertAll(() -> assertRefused(app, "/declared"), () -> assertRefused(app, "/proxied"));
        }
    }

    private static void assertRefused(TestApps.Deployed app, String path) throws Exception {
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(app.uri(path)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() == 401 || response.statusCode() == 403,
                () -> path + " answered " + response.statusCode() + ": " + response.body());
    }
}
