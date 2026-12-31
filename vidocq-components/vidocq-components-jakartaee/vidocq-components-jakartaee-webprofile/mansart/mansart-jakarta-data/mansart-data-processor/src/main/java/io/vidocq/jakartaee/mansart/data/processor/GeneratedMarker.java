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
package io.vidocq.jakartaee.mansart.data.processor;

/**
 * The line each generated source carries where {@code @Generated} would stand. The annotation lives in the
 * {@code java.compiler} module, so an application module would have to read it only to compile the generated
 * sources (Vidocq/vidocq#1241): the processor writes it as a comment instead.
 */
final class GeneratedMarker {

    /** The comment, without line terminator. */
    static final String LINE = "// @Generated(\"" + MansartProcessor.class.getName()
            + "\") commented to avoid require in module: the annotation lives in java.compiler";

    private GeneratedMarker() {
    }
}
