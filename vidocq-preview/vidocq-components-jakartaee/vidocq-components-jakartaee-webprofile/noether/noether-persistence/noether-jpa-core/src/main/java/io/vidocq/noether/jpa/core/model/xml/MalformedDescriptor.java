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
package io.vidocq.noether.jpa.core.model.xml;

import jakarta.persistence.PersistenceException;
import java.io.CharConversionException;
import java.io.IOException;
import javax.xml.stream.Location;
import javax.xml.stream.XMLStreamException;

/** The error of a descriptor that the XML parser refuses. */
public final class MalformedDescriptor {

    private MalformedDescriptor() {
    }

    /**
     * The error of {@code source}, with the line and the column of {@code failure}. Neither its message nor the
     * exception as a cause: the parser quotes the text around the error, which may be a value of the descriptor. A
     * failure of the stream, not of the text, stays the cause: it has no place, or an {@link IOException} under it once
     * the parser has read the start of the text. A byte outside the encoding is an error of the text.
     */
    public static PersistenceException error(String source, XMLStreamException failure) {
        Location at = failure.getLocation();
        if (at == null) {
            return new PersistenceException("Unable to parse " + source + ": " + failure.getMessage(), failure);
        }
        if (failure.getNestedException() instanceof IOException io && !(io instanceof CharConversionException)) {
            return new PersistenceException("Unable to read " + source + ": " + io.getMessage(), io);
        }
        return new PersistenceException("Unable to parse " + source + ": not well-formed XML at line "
            + at.getLineNumber() + ", column " + at.getColumnNumber());
    }
}
