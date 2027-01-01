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
package io.vidocq.microprofile.grimm.internal.invoker;

import io.vidocq.microprofile.grimm.internal.ApplicationClasses;
import io.vidocq.microprofile.grimm.internal.config.FilterConfig;
import org.eclipse.microprofile.openapi.OASFilter;
import org.eclipse.microprofile.openapi.models.Components;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.eclipse.microprofile.openapi.models.Operation;
import org.eclipse.microprofile.openapi.models.PathItem;
import org.eclipse.microprofile.openapi.models.callbacks.Callback;
import org.eclipse.microprofile.openapi.models.headers.Header;
import org.eclipse.microprofile.openapi.models.media.Content;
import org.eclipse.microprofile.openapi.models.media.MediaType;
import org.eclipse.microprofile.openapi.models.parameters.Parameter;
import org.eclipse.microprofile.openapi.models.parameters.RequestBody;
import org.eclipse.microprofile.openapi.models.responses.APIResponse;
import org.eclipse.microprofile.openapi.models.responses.APIResponses;
import org.eclipse.microprofile.openapi.models.servers.Server;
import org.eclipse.microprofile.openapi.models.tags.Tag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Invokes the configured {@link OASFilter} to post-process the OpenAPI model.
 *
 * <p>Spec §4.3 — filter sequence (leaf nodes upward, {@code filterOpenAPI} last):
 * {@code filterPathItem}, {@code filterOperation}, {@code filterParameter},
 * {@code filterRequestBody}, {@code filterAPIResponse}, {@code filterSchema},
 * {@code filterHeader}, {@code filterTag}, {@code filterServer}, {@code filterLink},
 * {@code filterCallback}, {@code filterSecurityScheme} (components scope), and
 * finally {@code filterOpenAPI}.</p>
 *
 * <p>Spec §4.3.1: any {@code filterXxx} returning {@code null} removes the element
 * from its parent collection (or clears the verb slot on a {@link PathItem}).</p>
 */
public final class FilterInvoker {

    /**
     * Applies the configured filter to the OpenAPI model.
     *
     * @param model  the OpenAPI model to filter (mutated in place)
     * @param config the configuration
     * @return the filtered model
     */
    public OpenAPI applyFilter(OpenAPI model, FilterConfig config) {
        if (!config.hasFilter() || model == null) {
            return model;
        }
        OASFilter filter = instantiateFilter(config.filterClassName());
        SchemaFilter schemas = new SchemaFilter(filter);

        filterPaths(model, filter, schemas);
        filterMap(model.getWebhooks(), item -> filterPathItemTree(item, filter, schemas), model::setWebhooks);
        filterTopLevelTags(model, filter);
        filterServers(model.getServers(), filter, model::setServers);
        filterComponents(model, filter, schemas);

        filter.filterOpenAPI(model);
        return model;
    }

    // -------------- Paths / PathItems / Operations --------------

    private void filterPaths(OpenAPI model, OASFilter filter, SchemaFilter schemas) {
        var paths = model.getPaths();
        Map<String, PathItem> pathItems = paths == null ? null : paths.getPathItems();
        if (pathItems == null || pathItems.isEmpty()) return;

        Map<String, PathItem> kept = new LinkedHashMap<>();
        for (Map.Entry<String, PathItem> e : pathItems.entrySet()) {
            PathItem filteredItem = filterPathItemTree(e.getValue(), filter, schemas);
            if (filteredItem == null) {
                continue;
            }
            kept.put(e.getKey(), filteredItem);
        }
        paths.setPathItems(kept);
    }

    /** A path item, wherever it sits (paths, webhooks, components, callbacks): what it holds, then the item itself. */
    private PathItem filterPathItemTree(PathItem candidate, OASFilter filter, SchemaFilter schemas) {
        filterOperations(candidate, filter, schemas);
        filterParameters(candidate.getParameters(), filter, schemas, candidate::setParameters);
        filterServers(candidate.getServers(), filter, candidate::setServers);
        return filter.filterPathItem(candidate);
    }

    private void filterOperations(PathItem item, OASFilter filter, SchemaFilter schemas) {
        for (PathItem.HttpMethod m : PathItem.HttpMethod.values()) {
            Operation op = getOperation(item, m);
            if (op != null) {
                filterOperationDetails(op, filter, schemas);
                // A null result removes the operation (spec §4.3.1).
                setOperation(item, m, filter.filterOperation(op));
            }
        }
    }

    private void filterOperationDetails(Operation op, OASFilter filter, SchemaFilter schemas) {
        filterParameters(op.getParameters(), filter, schemas, op::setParameters);

        RequestBody rb = op.getRequestBody();
        if (rb != null) {
            op.setRequestBody(filterRequestBodyTree(rb, filter, schemas));
        }

        APIResponses responses = op.getResponses();
        if (responses != null && responses.getAPIResponses() != null) {
            Map<String, APIResponse> keptResponses = new LinkedHashMap<>();
            for (Map.Entry<String, APIResponse> entry : responses.getAPIResponses().entrySet()) {
                APIResponse filtered = filterResponseTree(entry.getValue(), filter, schemas);
                if (filtered == null) {
                    continue;
                }
                keptResponses.put(entry.getKey(), filtered);
            }
            responses.setAPIResponses(keptResponses);
        }

        if (op.getCallbacks() != null) {
            filterMap(op.getCallbacks(), callback -> filterCallbackTree(callback, filter, schemas), op::setCallbacks);
        }
        filterServers(op.getServers(), filter, op::setServers);
    }

    private RequestBody filterRequestBodyTree(RequestBody body, OASFilter filter, SchemaFilter schemas) {
        RequestBody filtered = filter.filterRequestBody(body);
        if (filtered != null) filterContentSchemas(filtered.getContent(), schemas);
        return filtered;
    }

    private APIResponse filterResponseTree(APIResponse candidate, OASFilter filter, SchemaFilter schemas) {
        filterContentSchemas(candidate.getContent(), schemas);
        filterMap(candidate.getHeaders(), header -> filterHeaderTree(header, filter, schemas), candidate::setHeaders);
        filterMap(candidate.getLinks(), filter::filterLink, candidate::setLinks);
        return filter.filterAPIResponse(candidate);
    }

    private Header filterHeaderTree(Header header, OASFilter filter, SchemaFilter schemas) {
        Header filtered = filter.filterHeader(header);
        if (filtered != null) {
            if (filtered.getSchema() != null) filtered.setSchema(schemas.apply(filtered.getSchema()));
            filterContentSchemas(filtered.getContent(), schemas);
        }
        return filtered;
    }

    /** A callback: the path items it holds, then the callback itself. */
    private Callback filterCallbackTree(Callback callback, OASFilter filter, SchemaFilter schemas) {
        filterMap(callback.getPathItems(), item -> filterPathItemTree(item, filter, schemas), callback::setPathItems);
        return filter.filterCallback(callback);
    }

    private Parameter filterParameterTree(Parameter parameter, OASFilter filter, SchemaFilter schemas) {
        Parameter filtered = filter.filterParameter(parameter);
        if (filtered != null) {
            if (filtered.getSchema() != null) filtered.setSchema(schemas.apply(filtered.getSchema()));
            filterContentSchemas(filtered.getContent(), schemas);
        }
        return filtered;
    }

    private void filterParameters(List<Parameter> params, OASFilter filter, SchemaFilter schemas,
                                  Consumer<List<Parameter>> setter) {
        if (params == null || params.isEmpty()) return;
        List<Parameter> kept = new ArrayList<>();
        for (Parameter p : params) {
            Parameter filtered = filterParameterTree(p, filter, schemas);
            if (filtered != null) kept.add(filtered);
        }
        setter.accept(kept);
    }

    private void filterContentSchemas(Content content, SchemaFilter schemas) {
        if (content == null || content.getMediaTypes() == null) return;
        for (Map.Entry<String, MediaType> e : content.getMediaTypes().entrySet()) {
            MediaType mt = e.getValue();
            if (mt != null && mt.getSchema() != null) {
                mt.setSchema(schemas.apply(mt.getSchema()));
            }
        }
    }

    private void filterServers(List<Server> servers, OASFilter filter,
                               Consumer<List<Server>> setter) {
        if (servers == null || servers.isEmpty()) return;
        List<Server> kept = new ArrayList<>();
        for (Server s : servers) {
            Server filtered = filter.filterServer(s);
            if (filtered != null) kept.add(filtered);
        }
        setter.accept(kept);
    }

    private void filterTopLevelTags(OpenAPI model, OASFilter filter) {
        List<Tag> tags = model.getTags();
        if (tags == null || tags.isEmpty()) return;
        List<Tag> kept = new ArrayList<>();
        for (Tag t : tags) {
            Tag filtered = filter.filterTag(t);
            if (filtered != null) kept.add(filtered);
        }
        model.setTags(kept);
    }

    // -------------- Components --------------

    private void filterComponents(OpenAPI model, OASFilter filter, SchemaFilter schemas) {
        Components c = model.getComponents();
        if (c == null) return;
        filterMap(c.getSchemas(), schemas::apply, c::setSchemas);
        filterMap(c.getHeaders(), header -> filterHeaderTree(header, filter, schemas), c::setHeaders);
        filterMap(c.getParameters(), parameter -> filterParameterTree(parameter, filter, schemas), c::setParameters);
        filterMap(c.getRequestBodies(), body -> filterRequestBodyTree(body, filter, schemas), c::setRequestBodies);
        filterMap(c.getResponses(), response -> filterResponseTree(response, filter, schemas), c::setResponses);
        filterMap(c.getLinks(), filter::filterLink, c::setLinks);
        filterMap(c.getCallbacks(), callback -> filterCallbackTree(callback, filter, schemas), c::setCallbacks);
        filterMap(c.getPathItems(), item -> filterPathItemTree(item, filter, schemas), c::setPathItems);
        filterMap(c.getSecuritySchemes(), filter::filterSecurityScheme, c::setSecuritySchemes);
    }

    private <V> void filterMap(Map<String, V> map, UnaryOperator<V> fn, Consumer<Map<String, V>> setter) {
        if (map == null || map.isEmpty()) return;
        Map<String, V> kept = new LinkedHashMap<>();
        for (Map.Entry<String, V> e : map.entrySet()) {
            V filtered = fn.apply(e.getValue());
            if (filtered != null) {
                kept.put(e.getKey(), filtered);
            }
        }
        setter.accept(kept);
    }

    // -------------- PathItem verb helpers --------------

    private static Operation getOperation(PathItem item, PathItem.HttpMethod m) {
        return switch (m) {
            case GET -> item.getGET();
            case POST -> item.getPOST();
            case PUT -> item.getPUT();
            case DELETE -> item.getDELETE();
            case PATCH -> item.getPATCH();
            case HEAD -> item.getHEAD();
            case OPTIONS -> item.getOPTIONS();
            case TRACE -> item.getTRACE();
        };
    }

    private static void setOperation(PathItem item, PathItem.HttpMethod m, Operation op) {
        switch (m) {
            case GET -> item.setGET(op);
            case POST -> item.setPOST(op);
            case PUT -> item.setPUT(op);
            case DELETE -> item.setDELETE(op);
            case PATCH -> item.setPATCH(op);
            case HEAD -> item.setHEAD(op);
            case OPTIONS -> item.setOPTIONS(op);
            case TRACE -> item.setTRACE(op);
        }
    }

    private OASFilter instantiateFilter(String filterClassName) {
        try {
            Class<?> filterClass = ApplicationClasses.load(filterClassName);
            return (OASFilter) filterClass.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Filter class not found: " + filterClassName, e);
        } catch (ClassCastException e) {
            throw new IllegalArgumentException("Class does not implement OASFilter: " + filterClassName, e);
        } catch (Exception e) {
            throw new IllegalArgumentException("Unable to instantiate or invoke filter: " + filterClassName, e);
        }
    }
}

