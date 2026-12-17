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
package io.vidocq.runtime.extensions.essentials.chappe;

import io.vidocq.runtime.spi.config.ConfigSource;
import io.vidocq.runtime.spi.config.VidocqConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The configuration as one mount reads it, which remembers the keys it was asked for. The provider of a mount type owns
 * its keys, and only its reads tell them: a key of the mount nobody asked for does nothing (BUG-20261205-13).
 */
final class MountKeys implements VidocqConfig {

    private final VidocqConfig config;
    private final Set<String> asked = new HashSet<>();

    MountKeys(VidocqConfig config) {
        this.config = config;
    }

    /** The keys of {@code prefix} that are set and were not asked for, sorted. */
    List<String> unread(String prefix) {
        List<String> unread = new ArrayList<>();
        for (String key : config.getPropertyNames()) {
            if (key.startsWith(prefix) && !asked.contains(key)
                    && config.getValue(key).filter(value -> !value.isBlank()).isPresent()) {
                unread.add(key);
            }
        }
        Collections.sort(unread);
        return unread;
    }

    @Override
    public Optional<String> getValue(String key) {
        asked.add(key);
        return config.getValue(key);
    }

    @Override
    public <T> Optional<T> getValue(String key, Class<T> type) {
        asked.add(key);
        return config.getValue(key, type);
    }

    @Override
    public <T> List<T> getValues(String key, Class<T> elementType) {
        asked.add(key);
        return config.getValues(key, elementType);
    }

    @Override
    public Iterable<String> getPropertyNames() {
        return config.getPropertyNames();
    }

    @Override
    public Iterable<ConfigSource> getConfigSources() {
        return config.getConfigSources();
    }

    @Override
    public Optional<String> activeProfile() {
        return config.activeProfile();
    }
}
