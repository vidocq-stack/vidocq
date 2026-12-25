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
package io.vidocq.archrules.fixture.plugin;

import org.apache.maven.plugins.annotations.Execute;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * A mojo that forks the lifecycle, has components injected with {@code @Inject} and parameters written the way the
 * older hand-written descriptors write them; {@code fixture/plugin.xml} describes it.
 */
@SuppressWarnings("java:S1874") // requiresDirectInvocation is deprecated, and the older descriptors still use it
@Mojo(name = "forking", requiresDirectInvocation = true)
@Execute(phase = LifecyclePhase.PROCESS_CLASSES)
public class ForkingMojo {

    /** Written with an empty {@code default-value}, which Maven reads as no default. */
    @Parameter(property = "forking.args")
    String args;

    /** Written as an empty configuration entry that names its own type. */
    @Parameter
    List<String> excludes;

    @Inject
    @Named("forking")
    Runnable runner;

    @Inject
    Executor executor;
}
