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
package io.vidocq.jakartaee.vauban.core.container;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;

/**
 * Opens a resource the scan found on a connection of its own. Through {@code URL.openStream()}, a {@code jar:} URL
 * reads the JDK's cached jar file, one for every reader of the JVM, and any {@link java.net.URLClassLoader} that
 * handed it out by {@code getResourceAsStream} closes it when that loader closes: in a parallel build, another
 * module's loader closes it in the middle of this read (BUG-20261226-20). Without the cache, the connection opens
 * a jar file that the returned stream alone holds and closes.
 */
final class OwnedResourceReads {

    private OwnedResourceReads() {
    }

    /** The content of {@code url}, read from a jar file the returned stream owns when it is a {@code jar:} URL. */
    static InputStream open(URL url) throws IOException {
        var connection = url.openConnection();
        connection.setUseCaches(false);
        return connection.getInputStream();
    }
}
