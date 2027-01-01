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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * {@link ReaderInterceptor} that records on the SERVER span of {@link HumboldtServerRequestFilter} the failure to
 * read a request entity, and tells {@link HumboldtSpanFinalizer} which failures the client caused: a body that is not
 * JSON, a value the target type refuses.
 *
 * <p>The failure goes on unchanged, so that an application mapper of its type still sees it. The finalizer then
 * answers a failure this interceptor recognised with a bare 400, and the span keeps its status unset, as
 * OpenTelemetry's HTTP conventions want for a 4xx on a SERVER span.</p>
 *
 * <p>A failure that says the server cannot bind the type at all, whatever the client sent, is not the client's: a
 * linkage, module access or reflective error in its causes (an {@code InvocationTargetException} apart, which only
 * says that application code refused the value). It stays a server error, as Cassini classifies it. Any other
 * failure counts as the client's, as for Cassini: a reader that fails on its own bug without such a cause, a
 * {@code NullPointerException} say, is answered 400 too.</p>
 *
 * <p>Server side only, and the outermost reader interceptor: it sees what every other interceptor lets escape.</p>
 */
@Provider
@ConstrainedTo(RuntimeType.SERVER)
@Priority(Integer.MIN_VALUE)
@jakarta.enterprise.context.Dependent
public class HumboldtEntityReadInterceptor implements ReaderInterceptor {

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");

    /** How many causes are inspected. */
    private static final int MAX_CAUSES = 16;

    /*
     * The two java.lang.reflect types are matched by name: the module keeps out of java.lang.reflect outside its
     * documented reflective fallbacks (architecture tests), and neither has a subclass in the JDK.
     */
    private static final String INACCESSIBLE_OBJECT = "java.lang.reflect.InaccessibleObjectException";
    private static final String INVOCATION_TARGET = "java.lang.reflect.InvocationTargetException";

    /** What this interceptor saw of an exception the finalizer gets. */
    enum ReadFailure {
        /** Not a read failure this interceptor saw: the finalizer records it. */
        NONE,
        /** A request body the client got wrong, already recorded on the span. */
        CLIENT,
        /** A read failure on the server's side, already recorded on the span. */
        SERVER
    }

    /**
     * The read failures this interceptor recorded, with whether the client caused them, until the finalizer maps
     * them. Each cause is kept too: a runtime may hand the mapper a cause rather than the failure (Cassini passes the
     * cause of an {@code IOException} that has one). Weak and by identity ({@code Throwable} keeps {@code Object}'s
     * {@code equals}): a failure no mapper sees is not kept.
     */
    private static final Map<Throwable, Boolean> READ_FAILURES = Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
        try {
            return context.proceed();
        } catch (IOException | RuntimeException e) {
            Span span = context.getProperty(HumboldtServerRequestFilter.SPAN_PROPERTY) instanceof Span s
                    ? s : Span.current();
            boolean serverSide = isServerSide(e);
            if (serverSide) {
                span.recordException(e);
            } else {
                // What the client sent is not in the event: the message of a reader may quote the value it refused,
                // and a span goes to everyone who reads the traces. The type tells what failed.
                span.addEvent("exception", Attributes.of(EXCEPTION_TYPE, typeOf(e)));
            }
            if (!(e instanceof WebApplicationException)) {
                remember(e, !serverSide);
            }
            throw e;
        }
    }

    /** The canonical name of the class of {@code failure}, as an {@code exception.type} is written, else its name. */
    private static String typeOf(Throwable failure) {
        String canonical = failure.getClass().getCanonicalName();
        return canonical != null ? canonical : failure.getClass().getName();
    }

    private static void remember(Throwable failure, boolean client) {
        Throwable t = failure;
        for (int i = 0; t != null && i < MAX_CAUSES; i++, t = t.getCause()) {
            READ_FAILURES.put(t, client);
        }
    }

    /**
     * What this interceptor saw of {@code failure}, or of one of its causes (a runtime may wrap it); forgets it.
     */
    static ReadFailure readFailure(Throwable failure) {
        Throwable t = failure;
        for (int i = 0; t != null && i < MAX_CAUSES; i++, t = t.getCause()) {
            Boolean client = READ_FAILURES.remove(t);
            if (client != null) return client ? ReadFailure.CLIENT : ReadFailure.SERVER;
        }
        return ReadFailure.NONE;
    }

    private static boolean isServerSide(Throwable failure) {
        Throwable t = failure;
        for (int i = 0; t != null && i < MAX_CAUSES; i++, t = t.getCause()) {
            String type = t.getClass().getName();
            if (t instanceof LinkageError || type.equals(INACCESSIBLE_OBJECT)
                    || (t instanceof ReflectiveOperationException && !type.equals(INVOCATION_TARGET))) {
                return true;
            }
        }
        return false;
    }
}
