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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import jakarta.json.bind.serializer.SerializationContext;
import jakarta.json.stream.JsonGenerator;

/**
 * The context one call of a type-level serializer is given: the very instance the serializer writes, handed back, is
 * written by {@code mapping}, as its class is written but without calling the serializer again (BUG-20261210-103,
 * BUG-20261210-104); any other value goes to the context of the registry.
 */
final class CodecSerializationContext implements SerializationContext {

    private final SerializationContext registry;
    private final Object written;
    private final BindingWriter mapping;

    CodecSerializationContext(SerializationContext registry, Object written, BindingWriter mapping) {
        this.registry = registry;
        this.written = written;
        this.mapping = mapping;
    }

    @Override
    public <T> void serialize(String key, T value, JsonGenerator generator) {
        if (isWritten(value)) {
            generator.writeKey(key);
            mapping.write(generator, value);
        } else {
            registry.serialize(key, value, generator);
        }
    }

    @Override
    public <T> void serialize(T value, JsonGenerator generator) {
        if (isWritten(value)) {
            mapping.write(generator, value);
        } else {
            registry.serialize(value, generator);
        }
    }

    // Identity on purpose: the instance handed back, not an equal one.
    @SuppressWarnings("ReferenceEquality")
    private boolean isWritten(Object value) {
        return value == written;
    }
}
