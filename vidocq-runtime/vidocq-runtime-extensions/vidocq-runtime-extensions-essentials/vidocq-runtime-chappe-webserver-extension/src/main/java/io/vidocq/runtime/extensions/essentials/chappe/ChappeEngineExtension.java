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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.vauban.core.container.VaubanContainerBuilder;
import io.vidocq.runtime.spi.VidocqConfiguration;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportSection;
import io.vidocq.runtime.spi.report.Verbosity;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Vidocq extension which installs the shared {@link ChappeMountPoint}.
 * <p>
 * Low priority (100): runs before contributing extensions (REST, Servlet, etc.)
 * so that they can call {@link ChappeMountPoint#instance()} in their
 * phase {@code onStart}.
 * </p>
 * <p>The effective startup of the Chappe servers is ensured by
 * {@link ChappeServerBootstrap} at the end of the chain (priority 10,000).</p>
 * <p><b>Startup report:</b> writes the {@code http} section, which declares every listener of the configuration
 * with the URL it really listens on, the {@value ChappeListener#HTTPS} listener when it started, and whether the
 * default listener only redirects to it. Its priority puts it before the sections that declare routes, so that they
 * print absolute URLs and read them through {@code routeUrls}: every {@code contribute} runs after every
 * {@code onStart}, when the servers are already listening. A listener an extension declared for itself, such as
 * the dev console's, is left to that extension's section.</p>
 */
public final class ChappeEngineExtension implements VidocqExtension, StartupReportContributor {

    private static final System.Logger LOG = System.getLogger(ChappeEngineExtension.class.getName());

    @Override
    public String name() {
        return "chappe-engine";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public void configure(VidocqConfiguration config) {
        ChappeMountPoint mp = new ChappeMountPoint();
        ChappeMountPoint.install(mp);
        LOG.log(System.Logger.Level.INFO, "Chappe engine: mount point ready");
    }

    @Override
    public String id() {
        return "http";
    }

    @Override
    public String title() {
        return "HTTP (Chappe)";
    }

    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        ChappeMountPoint mp;
        try {
            mp = ChappeMountPoint.instance();
        } catch (IllegalStateException _) {
            section.summary("no listener started");
            return;
        }
        List<String> names = new ArrayList<>();
        for (ChappeMountPoint.Declaration d : mp.declarations()) {
            if (d.owner() == null) {
                names.add(d.listener().name());
            }
        }
        if (!names.contains(ChappeListener.HTTPS)) {
            // Not a declaration: the HTTPS listener serves the routes of the default one over TLS.
            names.add(ChappeListener.HTTPS);
        }
        List<String> started = new ArrayList<>();
        for (String name : names) {
            declare(mp, name, section).ifPresent(started::add);
        }
        if (started.isEmpty()) {
            section.summary("no listener started");
        } else if (context.verbosity() == Verbosity.DETAILED) {
            // Each listener has its line below the summary: naming them again printed every one twice.
            section.summary(started.size() + (started.size() == 1 ? " listener" : " listeners"));
        } else {
            section.summary(String.join(", ", started));
        }
    }

    /**
     * Declares a listener of the configuration, or the HTTPS one, in the section, when it started.
     *
     * @return its words in the summary, empty when it did not start
     */
    private static Optional<String> declare(ChappeMountPoint mp, String name, StartupReportSection section) {
        Optional<String> url = mp.boundUrl(name);
        if (url.isEmpty()) {
            return Optional.empty();
        }
        section.listener(name, url.get());
        boolean redirects = mp.redirectsToHttps(name);
        if (redirects) {
            // vidocq.http.insecure-requests=redirect: nothing is served there.
            section.row(name + " redirects to", mp.boundUrl(ChappeListener.HTTPS).orElse(ChappeListener.HTTPS));
        }
        // What a TLS listener speaks: protocols, cipher suites, client certificate (vidocq#877).
        mp.tlsDescription(name).ifPresent(tls -> section.row(name + " tls", tls));
        // The Strict-Transport-Security header it adds to every response (vidocq#880).
        mp.hstsHeader(name).ifPresent(hsts -> section.row(name + " hsts", hsts));
        // The proxies it trusts to say the scheme, the client and the host of a request (vidocq#884).
        mp.trustedProxies(name).ifPresent(proxies -> section.row(name + " trusted proxies", proxies));
        // A prefix several mounts share: who is asked, in which order (vidocq#802).
        mp.sharedPrefixes(name).forEach((prefix, owners) -> section.list(name + " " + prefix, owners));
        return Optional.of(name + " " + url.get() + (redirects ? " (redirects to https)" : ""));
    }

    @Override
    public void beforeStart(VaubanContainerBuilder builder) {
        // Nothing: the instance is statically exposed via ChappeMountPoint.instance().
        // A CDI integration by @Produces can be added without changing the API.
    }
}
