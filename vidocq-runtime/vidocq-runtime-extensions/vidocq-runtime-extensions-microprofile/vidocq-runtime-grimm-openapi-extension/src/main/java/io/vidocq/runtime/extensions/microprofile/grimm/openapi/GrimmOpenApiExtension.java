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
package io.vidocq.runtime.extensions.microprofile.grimm.openapi;

import io.vidocq.transport.chappe.api.Body;
import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;
import io.vidocq.microprofile.grimm.cdi.GrimmModelCache;
import io.vidocq.microprofile.grimm.cdi.OpenApiResource;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeListener;
import io.vidocq.runtime.extensions.essentials.chappe.ChappeMountPoint;
import io.vidocq.runtime.spi.ExtensionContext;
import io.vidocq.runtime.spi.VidocqExtension;
import io.vidocq.runtime.spi.config.VidocqConfig;
import io.vidocq.runtime.spi.report.StartupReportContext;
import io.vidocq.runtime.spi.report.StartupReportContributor;
import io.vidocq.runtime.spi.report.StartupReportSection;
import jakarta.enterprise.inject.spi.BeanManager;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.PathItem;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Vidocq extension that serves the Grimm (MicroProfile OpenAPI 4.2) document at {@code /openapi}.
 *
 * <p>The OpenAPI model is assembled at startup by grimm-cdi-vauban's CDI BuildCompatibleExtension and
 * cached in {@code GrimmModelCache}. This extension looks up grimm's {@link OpenApiResource} bean and
 * renders it through a thin Chappe {@link io.vidocq.transport.chappe.api.Handler}, so the document is served on
 * the same Chappe engine (and origin) as the Swagger UI from
 * {@code vidocq-runtime-grimm-openapi-ui-extension} — no CORS involved.</p>
 *
 * <h3>Why not Cassini?</h3>
 * <p>Cassini's runtime dispatch is driven by build-time generated route metadata (ServiceLoader
 * {@code RouteRegistry}) produced by the cassini codegen APT from <em>source</em> {@code @Path}
 * classes. Grimm's {@code OpenApiResource} lives in a dependency jar and is never part of a codegen
 * compilation, so Cassini cannot dispatch it. Reusing {@link OpenApiResource#render(String, String)}
 * over a Chappe handler yields the exact same output without depending on the REST layer.</p>
 *
 * <h3>Prerequisite</h3>
 * <p>This only mounts {@code /openapi} when grimm is actually active in the container, i.e. when
 * {@code grimm-cdi-vauban} is a functional vauban bean archive (ships a vauban bean index and
 * registers its CDI {@code BuildCompatibleExtension}, like {@code knock-cdi-vauban} does). As long
 * as grimm-cdi-vauban ships without that wiring, {@link io.vidocq.microprofile.grimm.cdi.GrimmModelCache} is not
 * a resolvable bean and the endpoint is skipped (a warning is logged). Enabling it is a grimm-side
 * packaging fix (vauban-processor + {@code META-INF/beans.xml} + BCE service file).</p>
 *
 * <h3>Lifecycle</h3>
 * <p>The Chappe router resolves mounts by first registration order (first match wins). This extension
 * registers {@code /openapi} at priority {@value #PRIORITY} — after the Swagger UI ({@code /openapi/ui},
 * priority 200) so the longer UI prefix is matched first, and before the Cassini catch-all
 * ({@code ""}, priority 500). {@code ChappeEngineExtension} (100) has installed the
 * {@link ChappeMountPoint} in its {@code configure} phase.</p>
 */
public final class GrimmOpenApiExtension implements VidocqExtension, StartupReportContributor {

    /** The model this boot serves, kept for the {@code openapi} section; {@code null} before and after. */
    private final AtomicReference<GrimmModelCache> served = new AtomicReference<>();

    private static final System.Logger LOG = System.getLogger(GrimmOpenApiExtension.class.getName());

    /** HTTP path the OpenAPI document is served on. */
    static final String MOUNT_PREFIX = "/openapi";

    /** The owner of the automatic REST mount, after the keys that configure it ({@code vidocq.rest.context-path}). */
    private static final String REST_MOUNT = "vidocq.rest";

    /** The keys of the declared mounts, and the end of the one that says what a mount serves. */
    private static final String MOUNT_KEYS = "vidocq.http.mount.";
    private static final String MOUNT_TYPE = ".type";

    /** After the Swagger UI (200, longer prefix), before the Cassini catch-all (500). */
    static final int PRIORITY = 300;

    @Override
    public String name() {
        return "grimm-openapi";
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    @Override
    public void onStart(ExtensionContext context) {
        // GrimmModelCache is a synthetic bean produced by grimm's CDI BuildCompatibleExtension.
        // It is only present if grimm-cdi-vauban is active as a vauban bean archive (vauban index +
        // BCE registration). When grimm is not wired that way, we log and skip the mount rather than
        // exposing an endpoint that would fail — see the class javadoc.
        GrimmModelCache cache = tryResolve(context.beanManager());
        if (cache == null) {
            LOG.log(System.Logger.Level.WARNING,
                    "Grimm is not active in the container (grimm-cdi-vauban is not a vauban bean "
                            + "archive: no vauban index / BCE registration). {0} not mounted.",
                    MOUNT_PREFIX);
            return;
        }
        ChappeMountPoint mounts = ChappeMountPoint.instance();
        List<String> restMounts = restMounts(context.config());
        cache.servedUnder(() -> restPath(restMounts, mounts::servedUnder));
        OpenApiResource resource = new OpenApiResource(cache);
        ChappeMountPoint.instance().mount(MOUNT_PREFIX, request -> render(resource, request));
        ChappeMountPoint.instance().advertise(ChappeListener.DEFAULT, "OpenAPI document", MOUNT_PREFIX);
        served.set(cache);
        LOG.log(System.Logger.Level.INFO, "OpenAPI document served at {0}", MOUNT_PREFIX);
    }

    /** The mounts that may serve the REST resources, by owner: the automatic one, then the declared ones. */
    static List<String> restMounts(VidocqConfig config) {
        List<String> owners = new ArrayList<>(List.of(REST_MOUNT));
        for (String key : config.getPropertyNames()) {
            if (key.startsWith(MOUNT_KEYS) && key.endsWith(MOUNT_TYPE)
                    && "restful".equals(config.getValue(key, String.class, ""))) {
                owners.add(key.substring(0, key.length() - MOUNT_TYPE.length()));
            }
        }
        return List.copyOf(owners);
    }

    /**
     * The path the REST resources are served under, for the document to give their URLs (MicroProfile OpenAPI 4.1 §5.4,
     * BUG-20261205-41). Nothing when none of {@code owners} mounted them, as when they are a Servlet of the Foy
     * deployment, nor when they are on several paths, which the one path of the document cannot say.
     */
    static Optional<String> restPath(List<String> owners, Function<String, Optional<String>> servedUnder) {
        Set<String> paths = new HashSet<>();
        for (String owner : owners) {
            servedUnder.apply(owner).ifPresent(paths::add);
        }
        return paths.size() == 1 ? Optional.of(paths.iterator().next()) : Optional.empty();
    }

    @Override
    public void onStop() {
        served.set(null);
    }

    @Override
    public String id() {
        return "openapi";
    }

    @Override
    public String title() {
        return "OpenAPI (Grimm)";
    }

    /**
     * The {@code openapi} section: how many operations the document describes, on how many paths, and links to the
     * document and to every page advertised under {@value #MOUNT_PREFIX}, the Swagger UI among them. Reads the model
     * Grimm already assembled: nothing is scanned again.
     */
    @Override
    public void contribute(StartupReportContext context, StartupReportSection section) {
        GrimmModelCache cache = served.get();
        if (cache == null) {
            section.summary("not served");
            return;
        }
        OpenAPI document = cache.getDocument();
        int paths = 0;
        int operations = 0;
        if (document != null && document.getPaths() != null && document.getPaths().getPathItems() != null) {
            for (PathItem item : document.getPaths().getPathItems().values()) {
                paths++;
                if (item != null && item.getOperations() != null) {
                    operations += item.getOperations().size();
                }
            }
        }
        section.summary(operations + " operation" + (operations == 1 ? "" : "s") + " on " + paths + " path"
                + (paths == 1 ? "" : "s"));
        for (ChappeMountPoint.Page page : ChappeMountPoint.instance().pages(ChappeListener.DEFAULT)) {
            if (page.path().startsWith(MOUNT_PREFIX)) {
                section.link(page.label(), ChappeListener.DEFAULT, page.path());
            }
        }
    }

    private static GrimmModelCache tryResolve(BeanManager beanManager) {
        try {
            return beanManager.createInstance().select(GrimmModelCache.class).get();
        } catch (RuntimeException _) {
            return null;
        }
    }

    /**
     * Renders the cached OpenAPI document, honouring {@code ?format=} and the {@code Accept} header. The document is at
     * {@value #MOUNT_PREFIX} (MicroProfile OpenAPI 4.1 §5.1): what the mount receives below it is not found
     * (BUG-20261205-42).
     */
    private static Response render(OpenApiResource resource, Request request) {
        if (!"/".equals(request.pathInfo())) {
            return Response.of(StatusCode.NOT_FOUND);
        }
        String format = request.queryParam("format").orElse(null);
        String accept = request.header("Accept").orElse(null);
        OpenApiResource.RenderedDocument doc = resource.render(format, accept);
        return Response.builder()
                .status(StatusCode.OK)
                .header("Content-Type", doc.mediaType())
                .body(Body.of(doc.body()))
                .build();
    }
}
