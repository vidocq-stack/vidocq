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

import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import java.io.File;
import java.util.List;

/** A mojo with every kind of parameter the descriptor check reads; {@code fixture/plugin.xml} describes it. */
@Mojo(name = "fixture",
      defaultPhase = LifecyclePhase.PROCESS_CLASSES,
      requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME,
      threadSafe = true)
public class FixtureMojo extends FixtureBaseMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    Object project;

    @Parameter(property = "fixture.scope", defaultValue = "project")
    String scope;

    @Parameter
    List<String> includes;

    @Parameter(defaultValue = "")
    String empty;

    @Parameter(alias = "dir", defaultValue = "${project.build.outputDirectory}")
    File outputDirectory;

    @Parameter(property = "fixture.sizes")
    int[] sizes;

    // @Component is deprecated for @Inject, but maven-plugin-plugin still writes it as a requirement: the check reads it.
    @SuppressWarnings("java:S1874")
    @Component(hint = "fixture")
    Runnable helper;

    String notAParameter;
}
