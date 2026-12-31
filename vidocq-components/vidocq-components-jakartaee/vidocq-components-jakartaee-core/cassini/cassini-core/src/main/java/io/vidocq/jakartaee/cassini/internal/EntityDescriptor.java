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
package io.vidocq.jakartaee.cassini.internal;

import jakarta.ws.rs.core.MediaType;

import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Objects;

/**
 * What a message body reader or writer is asked about an entity: the Java type, its generic type, the annotations of
 * the place it comes from and the media type. These four values are what a reader or writer interceptor may change.
 *
 * @param type        the Java type of the entity
 * @param genericType the generic type of the entity
 * @param annotations the annotations of the parameter, field or method the entity comes from; may be {@code null}
 * @param mediaType   the media type of the entity
 */
@SuppressWarnings("ArrayRecordComponent") // equals, hashCode and toString read the array by content
public record EntityDescriptor(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {

    @Override public boolean equals(Object other) {
        return other instanceof EntityDescriptor(Class<?> t, Type g, Annotation[] a, MediaType m)
                && Objects.equals(type, t) && Objects.equals(genericType, g) && Arrays.equals(annotations, a)
                && Objects.equals(mediaType, m);
    }

    @Override public int hashCode() {
        return Objects.hash(type, genericType, Arrays.hashCode(annotations), mediaType);
    }

    @Override public String toString() {
        return "EntityDescriptor[type=" + type + ", genericType=" + genericType + ", annotations="
                + Arrays.toString(annotations) + ", mediaType=" + mediaType + "]";
    }
}
