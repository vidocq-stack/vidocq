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
/**
 * {@code @Resource} injection for CDI beans, on top of the {@code java:} namespace of vauban-naming: a build
 * compatible extension turns every {@code @Resource} field and setter of a bean into an {@code @Inject} point
 * qualified by the {@code java:} name the annotation denotes, and synthesises the beans that answer those points
 * by looking the name up in the running container. A class-level {@code @Resource} binds its reference in the
 * component environment, as a link when it names a target.
 */
module io.vidocq.jakartaee.vauban.resources {
    // The build compatible extension SPI, the lang model, jakarta.inject and — transitively —
    // jakarta.annotation, whose @Resource this module reads.
    requires transitive jakarta.cdi;
    // JndiBindings, Binder and JndiTarget: a class-level @Resource binds its reference through them.
    requires transitive io.vidocq.jakartaee.vauban.naming;
    // InitialContext, in the creator that answers an injection point and in the start check.
    requires java.naming;

    exports io.vidocq.jakartaee.vauban.resources;

    provides jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension
            with io.vidocq.jakartaee.vauban.resources.ResourcesExtension;
}
