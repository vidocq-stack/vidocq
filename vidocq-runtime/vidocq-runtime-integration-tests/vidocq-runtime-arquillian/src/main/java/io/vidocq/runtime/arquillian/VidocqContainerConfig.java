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
package io.vidocq.runtime.arquillian;

import org.jboss.arquillian.container.spi.ConfigurationException;
import org.jboss.arquillian.container.spi.client.container.ContainerConfiguration;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuration for the embedded Vidocq Arquillian container.
 */
public class VidocqContainerConfig implements ContainerConfiguration {

    private String host = "localhost";
    private int port = 0; // 0 = random port
    /**
     * Serves each archive's servlets under {@code /<archive name>}, as a servlet container deploys a
     * WAR: the Servlet TCK builds its request URIs from that context path. Off by default.
     */
    private boolean servletContextPerArchive;
    /**
     * Serves each deployment over the runtime's HTTPS listener ({@code vidocq.https.*}) on a free port, and reports
     * that port to the tests: the container of {@code @TargetsContainer("https")}. The key material comes from
     * {@link #configuration}. Off by default.
     */
    private boolean https;
    /**
     * Runtime configuration of each boot, {@code key=value} entries separated by {@code ;} or line breaks. Arquillian
     * folds the lines of an {@code arquillian.xml} property into one: there, end each entry with {@code ;}.
     */
    private String configuration;

    @Override
    public void validate() throws ConfigurationException {
        if (port < 0 || port > 65535) {
            throw new ConfigurationException("Invalid port: " + port);
        }
        parse(configuration);
    }

    public boolean isHttps() {
        return https;
    }

    public void setHttps(boolean https) {
        this.https = https;
    }

    public String getConfiguration() {
        return configuration;
    }

    public void setConfiguration(String configuration) {
        this.configuration = configuration;
    }

    /**
     * The entries of {@link #getConfiguration()}, in order: each boot of the container sets them as system properties,
     * and clears them at undeploy. A line that starts with {@code #} is a comment.
     */
    Map<String, String> configurationProperties() {
        try {
            return parse(configuration);
        } catch (ConfigurationException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static Map<String, String> parse(String text) throws ConfigurationException {
        if (text == null) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\\R", -1)) {
            if (line.isBlank() || line.strip().startsWith("#")) continue;
            for (String entry : line.split(";", -1)) {
                if (entry.isBlank()) continue;
                int equals = entry.indexOf('=');
                if (equals <= 0) {
                    throw new ConfigurationException("configuration: '" + entry.strip() + "' is not key=value");
                }
                out.put(entry.substring(0, equals).strip(), entry.substring(equals + 1).strip());
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public boolean isServletContextPerArchive() {
        return servletContextPerArchive;
    }

    public void setServletContextPerArchive(boolean servletContextPerArchive) {
        this.servletContextPerArchive = servletContextPerArchive;
    }
}
