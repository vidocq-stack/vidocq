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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.transport.chappe.api.Request;
import io.vidocq.transport.chappe.api.Response;
import io.vidocq.transport.chappe.api.StatusCode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The console's page, its HTML document, {@code index.html}, served by the console itself rather than as a static
 * file: on the loopback of a dev boot it is the only answer that carries the action token, in
 * {@code <meta name="vidocq-console-token" content="...">}, which the page's script reads once when it loads (ADR
 * 0001, amendment 4). The snapshot, which any client let in by {@link HostGuard} reads, never carries it.
 *
 * <p>The document is served to a page load only: a request whose {@code Sec-Fetch-Dest} is not {@code document} or
 * whose {@code Sec-Fetch-Mode} is not {@code navigate}, when the browser sends them, gets {@code 403}, so a script, a
 * {@code fetch} or a frame of a page gets no token. A client that sends neither, an older browser or a program, is let
 * in by the {@code Host} check alone, as before. The document carries {@code Cache-Control: no-store}, so no cache
 * keeps the token, and {@code X-Frame-Options: DENY}; {@link ConsoleHandler} gives it
 * {@value #CONTENT_SECURITY_POLICY} in place of the console's policy.
 *
 * <p>The template is read on the first request, not when the class loads: a page missing from the module, or without
 * a {@code <head>}, gets {@code 500} with no token, and the console's other answers go on.
 *
 * <p>This raises the cost of reading the token; it is no authentication. A program on the machine downloads the
 * document as a browser does and reads the token in it: on the loopback, the console trusts whoever can reach it on
 * the machine, as {@code dev-console.adoc} says.
 */
final class ConsoleDocument {

    /** The {@code name} of the {@code <meta>} element that carries the token. */
    static final String TOKEN_META = "vidocq-console-token";
    /** The policy of the document: the console's, and no {@code <base>}, no form sent elsewhere. */
    static final String CONTENT_SECURITY_POLICY =
            "default-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
    /** Where the template is, among the page's resources: outside any package, so nothing to open. */
    static final String RESOURCE = DevConsoleExtension.PAGE_RESOURCES + "/index.html";

    private static final String HEAD = "<head>";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String TEXT = "text/plain; charset=utf-8";
    private static final String CACHE_CONTROL = "Cache-Control";
    private static final String NO_STORE = "no-store";

    /** The template, once read; {@code null} until then, and while it cannot be. */
    private static volatile String template;

    private ConsoleDocument() {
    }

    /** Whether {@code path} names the document: the root of the console, or {@code /index.html}. */
    static boolean names(String path) {
        return path == null || path.isEmpty() || "/".equals(path) || "/index.html".equals(path);
    }

    /**
     * The document for {@code request}, from the module's template.
     *
     * @param actions the actions of a dev boot, {@code null} in any other
     * @see #serve(Request, ConsoleActions, String)
     */
    static Response serve(Request request, ConsoleActions actions) {
        return serve(request, actions, template());
    }

    /**
     * The document for {@code request}, its method {@code GET} or {@code HEAD} and its {@code Host} already let in:
     * {@code 403} for a request that is no page load; {@code 500}, with no token, when there is no template;
     * otherwise the page, with the token when the boot's actions need one ({@link ConsoleActions.Access#TOKEN}).
     *
     * @param actions the actions of a dev boot, {@code null} in any other
     * @param page    the template, which has a {@code <head>}, or {@code null} when it could not be read
     */
    static Response serve(Request request, ConsoleActions actions, String page) {
        if (!pageLoad(request)) {
            return text(StatusCode.FORBIDDEN, "The dev console's page is served to a page load only.");
        }
        if (page == null) {
            return text(StatusCode.INTERNAL_SERVER_ERROR, "The dev console's page is missing from its module.");
        }
        String token = actions != null && actions.access() == ConsoleActions.Access.TOKEN ? actions.token() : null;
        return Response.builder()
                .status(StatusCode.OK)
                .header(CONTENT_TYPE, "text/html; charset=utf-8")
                .header(CACHE_CONTROL, NO_STORE)
                .header("X-Frame-Options", "DENY")
                .body(render(page, token))
                .build();
    }

    private static Response text(StatusCode status, String message) {
        return Response.builder()
                .status(status)
                .header(CONTENT_TYPE, TEXT)
                .header(CACHE_CONTROL, NO_STORE)
                .body(message)
                .build();
    }

    /**
     * Whether {@code request} is a top-level page load: its {@code Sec-Fetch-Dest} {@code document} and its
     * {@code Sec-Fetch-Mode} {@code navigate}, each when it is sent.
     */
    private static boolean pageLoad(Request request) {
        return request.header("Sec-Fetch-Dest").map("document"::equalsIgnoreCase).orElse(true)
                && request.header("Sec-Fetch-Mode").map("navigate"::equalsIgnoreCase).orElse(true);
    }

    /**
     * {@code page}, with {@code token}, hex digits as {@link ConsoleActions#newToken()} draws them, in a
     * {@code <meta>} element first in its {@code <head>}; as it is when {@code token} is {@code null}.
     *
     * @param page a template that has a {@code <head>}
     */
    static String render(String page, String token) {
        if (token == null) {
            return page;
        }
        int at = page.indexOf(HEAD) + HEAD.length();
        return page.substring(0, at) + "\n<meta name=\"" + TOKEN_META + "\" content=\"" + token + "\">"
                + page.substring(at);
    }

    /** The template of the module, read on the first call that finds it; {@code null} while it cannot be read. */
    private static String template() {
        String read = template;
        if (read == null) {
            read = read(ConsoleDocument.class.getClassLoader().getResourceAsStream(RESOURCE));
            template = read;
        }
        return read;
    }

    /**
     * The text of {@code in}, closed after, when it is a template: {@code null} when there is no stream, when it
     * cannot be read, or when it has no {@code <head>} to put the token in.
     *
     * @param in the template, or {@code null} when the resource is missing
     */
    static String read(InputStream in) {
        if (in == null) {
            return null;
        }
        try (in) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return text.contains(HEAD) ? text : null;
        } catch (IOException _) {
            return null;
        }
    }
}
