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
package io.vidocq.runtime.cli;

/**
 * A command line the CLI cannot follow, or a refusal it explains: the message goes to stderr, and the process exits
 * with {@link #exitCode()}.
 */
public final class CliException extends RuntimeException {

    /** The exit status of a failure, the default. */
    public static final int FAILURE = 1;
    /**
     * The exit status of a command whose own answer is {@value #FAILURE} (a check that found something): a command line
     * it cannot follow is told apart by it ({@code vidocq migrate analyze}, Vidocq/vidocq#1402).
     */
    public static final int USAGE = 2;

    private final int exitCode;

    public CliException(String message) {
        this(message, FAILURE);
    }

    public CliException(String message, int exitCode) {
        super(message);
        this.exitCode = exitCode;
    }

    /** The exit status of the process. */
    public int exitCode() {
        return exitCode;
    }
}
