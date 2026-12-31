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
package io.vidocq.microprofile.humboldt.rest;

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The mapper answers an exception no application mapper handles as the runtime would without it: a bare 500 that
 * tells the client nothing of the failure (CWE-209), and an ERROR line that keeps it for the operator
 * (BUG-20261114-01). A request body the client got wrong, which {@link HumboldtEntityReadInterceptor} recognised, is a
 * bare 400 and one DEBUG line, never an error per request (BUG-20261216-07).
 */
class HumboldtSpanFinalizerTest {

    private record Entry(System.Logger.Level level, String message, Throwable thrown) { }

    private final List<Entry> logged = new ArrayList<>();

    private Response map(Throwable exception) {
        System.Logger recording = new System.Logger() {
            @Override public String getName() { return "recording"; }
            @Override public boolean isLoggable(System.Logger.Level level) { return true; }
            @Override public void log(System.Logger.Level level, ResourceBundle bundle, String msg, Throwable thrown) {
                logged.add(new Entry(level, msg, thrown));
            }
            @Override public void log(System.Logger.Level level, ResourceBundle bundle, String format, Object... params) {
                logged.add(new Entry(level, MessageFormat.format(format, params), null));
            }
        };
        System.Logger previous = HumboldtSpanFinalizer.useLogger(recording);
        try {
            return new HumboldtSpanFinalizer().toResponse(exception);
        } finally {
            HumboldtSpanFinalizer.useLogger(previous);
        }
    }

    @Test
    void anUnmappedExceptionAnswersABare500WithoutItsMessage() {
        Response response = map(new IllegalStateException("secret detail 42"));

        assertEquals(500, response.getStatus());
        assertFalse(response.hasEntity(), () -> "entity: " + response.getEntity());
        assertEquals(null, response.getMediaType());
    }

    @Test
    void anUnmappedExceptionIsLoggedOnceAtErrorWithItsCause() {
        IllegalStateException failure = new IllegalStateException("secret detail 42");

        map(failure);

        assertEquals(1, logged.size(), logged::toString);
        assertEquals(System.Logger.Level.ERROR, logged.getFirst().level());
        assertSame(failure, logged.getFirst().thrown());
    }

    /** Has {@link HumboldtEntityReadInterceptor} see {@code failure} from the reader, and returns what it rethrows. */
    private static Exception throughTheInterceptor(Exception failure) {
        ReaderInterceptorContext context = (ReaderInterceptorContext) Proxy.newProxyInstance(
                HumboldtSpanFinalizerTest.class.getClassLoader(), new Class<?>[] {ReaderInterceptorContext.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("proceed")) throw failure;
                    return null;
                });
        return assertThrows(Exception.class, () -> new HumboldtEntityReadInterceptor().aroundReadFrom(context));
    }

    @Test
    void aBodyTheClientGotWrongAnswersABare400AndOneDebugLineWithoutTheException() {
        Exception failure = throughTheInterceptor(new IllegalArgumentException("Unexpected character 'n' at 0"));

        Response response = map(failure);

        assertEquals(400, response.getStatus());
        assertFalse(response.hasEntity(), () -> "entity: " + response.getEntity());
        assertEquals(1, logged.size(), logged::toString);
        assertEquals(System.Logger.Level.DEBUG, logged.getFirst().level());
        assertNull(logged.getFirst().thrown(), "no stack trace");
        assertFalse(logged.getFirst().message().contains("Unexpected character"), logged.getFirst().message());
    }

    @Test
    void aBodyTheClientGotWrongIsRecognisedThroughTheWrapperOfTheRuntime() {
        Exception failure = throughTheInterceptor(new IOException("truncated"));

        assertEquals(400, map(new jakarta.ws.rs.ProcessingException(failure)).getStatus());
    }

    @Test
    void aTypeTheServerCannotBindStaysAServerError() {
        Exception failure = throughTheInterceptor(new IllegalStateException("cannot bind",
                new IllegalAccessException("module io.vidocq.app does not open io.vidocq.app.dto")));

        Response response = map(failure);

        assertEquals(500, response.getStatus());
        assertEquals(System.Logger.Level.ERROR, logged.getFirst().level());
    }

    @Test
    void aWebApplicationExceptionKeepsItsOwnResponseAndIsNotLogged() {
        NotFoundException notFound = new NotFoundException();

        Response response = map(notFound);

        assertSame(notFound.getResponse(), response);
        assertTrue(logged.isEmpty(), logged::toString);
    }
}
