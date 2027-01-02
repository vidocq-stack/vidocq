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
package io.vidocq.transport.chappe.api;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Semaphore;

/**
 * A count of the files a server holds open at once to answer requests, and the places still free in it.
 * <p>
 * A file body that is opened when the handler builds its response, and read when the transport writes it, holds a file
 * descriptor in between: for as long as a client leaves its windows nearly closed, or reads slowly. What a server may
 * hold that way is bounded twice, by each connection (over HTTP/2, a connection carries many streams) and by the
 * server: {@link Request#openFiles()} is the count a handler takes its file from, and {@link OpenFile#open} refuses a
 * file when no place is free, so that the handler answers {@code 503} instead of waiting while it holds nothing.
 */
public interface OpenFiles {

    /**
     * Takes one place, if one is free.
     *
     * @return the place, to be closed when the file is closed; {@code null} when none is free
     */
    Permit tryAcquire();

    /**
     * A place taken in an {@link OpenFiles}. Closing it more than once gives it back once.
     */
    interface Permit extends AutoCloseable {

        /** Gives the place back; never throws. */
        @Override
        void close();
    }

    /** Thrown by {@link OpenFile#open} when every place is taken: the file is not opened. */
    final class ExhaustedException extends IOException {

        private static final long serialVersionUID = 1L;

        ExhaustedException() {
            super("no place is free for one more open file");
        }
    }

    /** A count with no limit: every place is free, always. */
    static OpenFiles unlimited() {
        return UnlimitedOpenFiles.INSTANCE;
    }

    /**
     * A count of {@code places} files at once.
     *
     * @param places the most files open at once; negative for no limit
     * @throws IllegalArgumentException when {@code places} is {@code 0}
     */
    static OpenFiles limited(int places) {
        if (places == 0) throw new IllegalArgumentException("places must be positive, or negative for no limit");
        return places < 0 ? unlimited() : of(new Semaphore(places));
    }

    /**
     * The count whose places are the permits of {@code permits}: a place taken is a permit acquired, given back when
     * it is closed. The transport shares the semaphore of its connection this way.
     */
    static OpenFiles of(Semaphore permits) {
        Objects.requireNonNull(permits, "permits");
        return () -> permits.tryAcquire() ? new OpenFilePlace(permits::release) : null;
    }

    /**
     * The count that takes a place in this count and in {@code other}, or none: a file is counted against both.
     */
    default OpenFiles and(OpenFiles other) {
        Objects.requireNonNull(other, "other");
        if (other == UnlimitedOpenFiles.INSTANCE) return this;
        if (this == UnlimitedOpenFiles.INSTANCE) return other;
        return () -> {
            Permit first = tryAcquire();
            if (first == null) return null;
            Permit second = other.tryAcquire();
            if (second == null) {
                first.close();
                return null;
            }
            return new OpenFilePlace(() -> {
                second.close();
                first.close();
            });
        };
    }
}
