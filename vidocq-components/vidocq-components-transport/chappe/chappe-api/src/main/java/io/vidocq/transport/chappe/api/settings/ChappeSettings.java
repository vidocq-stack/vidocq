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
package io.vidocq.transport.chappe.api.settings;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The settings of a Chappe server: a lookup from a key to its value, as text. {@link ServerSettings} reads them:
 * listeners, TLS, trusted proxies, limits, mounts.
 *
 * <p>A key has no prefix: {@code http.port}, {@code tls.cert}, {@code listener.admin.port}. Where the values come from
 * is the caller's: {@link #load()} reads them for an application that uses Chappe alone, a runtime that has its own
 * configuration implements {@link #value(String)} over it.</p>
 *
 * <pre>{@code
 * ChappeSettings settings = ChappeSettings.load();          // -Dchappe.http.port=9090, CHAPPE_HTTP_PORT, chappe.properties
 * try (Listeners listeners = ServerSettings.read(settings).listen(router)) {
 *     listeners.start();
 * }
 * }</pre>
 *
 * <p>Only {@link #value(String)} must be implemented. The three other methods have defaults that suit a plain map;
 * an implementation over layered sources overrides them:</p>
 * <ul>
 *   <li>{@link #keys()} lists the keys that are set, where the sources can list them: it is how a key nobody knows
 *       under {@code tls.} is refused, and how the mounts of {@code http.mount.<name>.*} are found;</li>
 *   <li>{@link #name(String)} is how a message names a key: {@code vidocq.http.port} for a runtime that writes it
 *       so;</li>
 *   <li>{@link #preferred(String, String)} says which of a key and its alias to read when sources of different
 *       priority set one each.</li>
 * </ul>
 */
@FunctionalInterface
public interface ChappeSettings {

    /**
     * The value of a key, as it is written; empty when it is not set. A blank value is read as not set: an
     * implementation may return it, the readers of this package leave it out.
     *
     * @param key the key without a prefix, such as {@code http.port}
     */
    Optional<String> value(String key);

    /**
     * The keys that are set, as {@link #value(String)} takes them. A source that cannot list its keys, such as the
     * environment, leaves them out: the keys {@link ServerSettings} knows are asked for by name as well.
     *
     * @return the keys; empty by default
     */
    default Set<String> keys() {
        return Set.of();
    }

    /**
     * The name of a key where these settings are written, for a message: {@code tls.cert} by default. Given the start
     * of a key, such as {@code tls.}, it answers the start of its name.
     *
     * @param key a key as {@link #value(String)} takes it, or the start of one
     */
    default String name(String key) {
        return key;
    }

    /**
     * Which of two keys that set the same thing to read, such as {@code listener.default.port} and its alias
     * {@code http.port}: the one the source of highest priority sets, so that the alias given on the command line
     * wins over the key written in a file, as any key would. Within one source the key wins, being the more specific.
     *
     * <p>The default knows no source: the key when it is set, else the alias. A blank value does not set a key.</p>
     *
     * @param key   the key
     * @param alias its alias
     * @return {@code key} or {@code alias}
     */
    default String preferred(String key, String alias) {
        return value(key).filter(value -> !value.isBlank()).isPresent() ? key : alias;
    }

    /**
     * The settings of an application that uses Chappe alone, read once, from the highest priority to the lowest:
     * <ol>
     *   <li>the system properties {@code chappe.<key>}: {@code -Dchappe.http.port=9090};</li>
     *   <li>the environment variables {@code CHAPPE_<KEY>}: {@code CHAPPE_HTTP_PORT} for {@code http.port}. A variable
     *       is looked up as MicroProfile Config does: {@code chappe.http.port}, then each character that is neither a
     *       letter nor a digit turned into {@code _}, then the same in upper case;</li>
     *   <li>the file {@code chappe.properties} of the working directory, its keys without a prefix:
     *       {@code http.port=9090};</li>
     *   <li>the resource {@code chappe.properties} of the class path or of the module path, read through the context
     *       class loader.</li>
     * </ol>
     * Both files are read as UTF-8, or as ISO-8859-1 when they are not valid UTF-8.
     *
     * @throws java.io.UncheckedIOException when a {@code chappe.properties} that exists cannot be read
     */
    static ChappeSettings load() {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return load(context != null ? context : ChappeSettings.class.getClassLoader());
    }

    /**
     * {@link #load()}, the resource {@code chappe.properties} read through {@code loader}.
     *
     * @param loader the class loader that finds the resource
     * @throws java.io.UncheckedIOException when a {@code chappe.properties} that exists cannot be read
     */
    static ChappeSettings load(ClassLoader loader) {
        return StandaloneSettings.load(loader);
    }

    /**
     * Settings of fixed values, for a test or an application that computes them.
     *
     * @param values the value of each key that is set; copied
     */
    static ChappeSettings of(Map<String, String> values) {
        Map<String, String> copy = Map.copyOf(values);
        return new ChappeSettings() {
            @Override
            public Optional<String> value(String key) {
                return Optional.ofNullable(copy.get(key));
            }

            @Override
            public Set<String> keys() {
                return copy.keySet();
            }
        };
    }
}
