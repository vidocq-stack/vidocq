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
package io.vidocq.runtime.maven;

import io.vidocq.archrules.PluginDescriptors;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The plugin descriptor is written by hand, and the unit tests set the mojo fields themselves: it must keep saying
 * what the mojo annotations declare, goal by goal and parameter by parameter, or Maven never sets a field
 * ({@code vidocq:check-module-info} threw a {@code NullPointerException} on its {@code session} under
 * {@code ./mvnw package}, BUG-20261031-11), or fails a goal on a parameter its mojo no longer has (the jpackage and
 * docker goals still declared a {@code project}). The {@code PluginDescriptor*Test} classes pin what each goal
 * documents on top of it: its properties, its forked phase, the defaults.
 */
class PluginDescriptorTest {

    @Test
    void theDescriptorSaysWhatTheMojosDeclare() throws IOException {
        PluginDescriptors.assertDescribesTheMojos(Path.of("target", "classes"));
    }
}
