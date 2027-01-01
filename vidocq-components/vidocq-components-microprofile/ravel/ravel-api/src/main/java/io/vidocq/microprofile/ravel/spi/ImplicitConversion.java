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
package io.vidocq.microprofile.ravel.spi;

import org.eclipse.microprofile.config.spi.Converter;

import java.io.Serial;
import java.util.function.Function;

/**
 * An implicit converter around a direct call, with the contract of Ravel's reflective implicit converter: a
 * {@code null} value is a {@link NullPointerException}, an empty one converts to {@code null}, any failure of the
 * factory becomes an {@link IllegalArgumentException}.
 *
 * <p>The value may be a secret typed in the wrong key, so no message this class writes quotes it: it names the
 * target type, and the class of the failure it wraps, which it does not keep as a cause, since the message of a
 * parsing failure usually quotes its input. The configuration, which knows the key, names it.</p>
 *
 * @param <T> the target type
 */
public final class ImplicitConversion<T> implements Converter<T> {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String typeName;
    private final transient Function<String, ? extends T> factory;

    private ImplicitConversion(String typeName, Function<String, ? extends T> factory) {
        this.typeName = typeName;
        this.factory = factory;
    }

    /** A converter to {@code type} through {@code factory} (a static method or a constructor reference). */
    public static <T> Converter<T> of(Class<T> type, Function<String, ? extends T> factory) {
        return new ImplicitConversion<>(type.getName(), factory);
    }

    /** A converter to the enum {@code type} through {@link Enum#valueOf(Class, String)}. */
    public static <E extends Enum<E>> Converter<E> ofEnum(Class<E> type) {
        return new ImplicitConversion<>("enum " + type.getName(), value -> {
            try {
                return Enum.valueOf(type, value);
            } catch (IllegalArgumentException _) {
                // Enum.valueOf's message quotes the value
                throw new Refusal("Cannot convert the value to enum " + type.getName());
            }
        });
    }

    /**
     * The refusal of a factory whose failure is a checked exception, for the code the annotation processor generates:
     * it names {@code typeName} and the class of {@code failure}, neither the value nor the failure's message, which
     * may quote it, and {@link #convert} lets it go as it is.
     */
    public static IllegalArgumentException refused(String typeName, Exception failure) {
        return new Refusal("Cannot convert the value to " + typeName + ": " + failure.getClass().getName());
    }

    /** A refusal already written without the value: {@link #convert} lets it go as it is. */
    private static final class Refusal extends IllegalArgumentException {
        @Serial
        private static final long serialVersionUID = 1L;

        Refusal(String message) {
            super(message);
        }
    }

    @Override
    public T convert(String value) {
        if (value == null) {
            throw new NullPointerException("value");
        }
        if (value.isEmpty()) {
            return null;
        }
        try {
            return factory.apply(value);
        } catch (Refusal e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "Cannot convert the value to " + typeName + ": " + e.getClass().getName());
        }
    }
}
