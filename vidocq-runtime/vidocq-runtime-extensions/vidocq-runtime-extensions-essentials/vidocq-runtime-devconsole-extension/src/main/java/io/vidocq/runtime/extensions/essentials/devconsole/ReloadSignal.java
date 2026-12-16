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

import io.vidocq.runtime.spi.report.LineText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Asks the {@code vidocq:dev} reload loop of this JVM to boot the application again on a fresh application layer, as
 * the plugin does after a recompile: a swap request written to the file {@value #PROPERTY} names. The loop polls the
 * time of that file and reads the request when it moves.
 *
 * <p>The request is the one {@code io.vidocq.runtime.core.ReloadRequest} reads, which this module cannot reach: the
 * {@code System.nanoTime()} of the request, then {@code swap <reason>}, then {@code sessions keep}. The classes do
 * not change, so the HTTP sessions can move to the new layer. It is written to a temporary file next to the reload
 * file, then moved over it in one step, so that the loop never reads half of it.
 */
final class ReloadSignal {

    /** The system property {@code vidocq:dev} sets to the reload file: no reload loop without it. */
    static final String PROPERTY = "vidocq.dev.reload.file";

    /** The reload file, {@code null} when this JVM runs no reload loop. */
    private final Path file;

    private ReloadSignal(Path file) {
        this.file = file;
    }

    /**
     * The signal of the reload file {@code property} names.
     *
     * @param property the value of {@value #PROPERTY}; {@code null} or blank when the launch runs no reload loop
     */
    static ReloadSignal of(String property) {
        return new ReloadSignal(property == null || property.isBlank() ? null : Path.of(property.strip()));
    }

    /** Whether a reload loop reads the file: without one, a swap cannot be asked for. */
    boolean available() {
        return file != null;
    }

    /**
     * Asks for a swap.
     *
     * @param reason what the loop logs after {@code restarting on a fresh application layer: }; one line
     * @throws IOException              when the request cannot be written; the file is then left as it was
     * @throws IllegalStateException    when no reload loop reads the file
     * @throws IllegalArgumentException when {@code reason} would not stay on one line; the file is left as it was
     */
    void swap(String reason) throws IOException {
        if (file == null) {
            throw new IllegalStateException("no reload loop: " + PROPERTY + " is not set");
        }
        String content = content(System.nanoTime(), reason);
        Path parent = file.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(parent, ".vidocq-console-reload", ".tmp");
        try {
            Files.writeString(tmp, content);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * The content of a swap request asked for at {@code nanoTime}, for {@code reason}.
     *
     * @throws IllegalArgumentException when {@code reason} holds a control, format or line separator character: the
     *                                  loop reads the file line by line, and logs the reason
     */
    static String content(long nanoTime, String reason) {
        if (!LineText.safe(reason)) {
            throw new IllegalArgumentException("the reason of a swap must stay on one line");
        }
        return nanoTime + "\nswap " + reason + "\nsessions keep\n";
    }
}
