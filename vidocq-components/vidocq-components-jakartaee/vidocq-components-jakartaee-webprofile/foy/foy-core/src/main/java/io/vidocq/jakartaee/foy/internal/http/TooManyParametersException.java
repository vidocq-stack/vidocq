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
package io.vidocq.jakartaee.foy.internal.http;

/**
 * A request with more parameters than {@link RequestLimits#maxParameterCount()} (query string, form
 * body and multipart fields together). An {@link IllegalStateException}, as {@code getParameter*}
 * throws for a form body above {@link RequestLimits#maxFormBodySize()}; left unhandled by the
 * application, it answers 400.
 */
public final class TooManyParametersException extends IllegalStateException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public TooManyParametersException(int limit) {
        super("the request has more parameters than maxParameterCount (" + limit + ")");
    }
}
