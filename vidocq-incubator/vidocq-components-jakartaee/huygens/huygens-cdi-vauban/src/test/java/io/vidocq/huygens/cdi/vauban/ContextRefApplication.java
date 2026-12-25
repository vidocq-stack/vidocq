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
package io.vidocq.huygens.cdi.vauban;

import jakarta.enterprise.concurrent.ContextServiceDefinition;
import jakarta.enterprise.concurrent.ManagedExecutorDefinition;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorDefinition;
import jakarta.enterprise.concurrent.ManagedThreadFactoryDefinition;

/**
 * Definitions whose {@code context} attribute names another definition of the same
 * deployment (PLAN.md point 2): the executor, the scheduled executor and the thread
 * factory capture with the propagated/cleared/unchanged lists of the named
 * {@code @ContextServiceDefinition}.
 */
@ContextServiceDefinition(name = "java:module/concurrent/ClearedContext",
        qualifiers = MyContextQualifier.class,
        propagated = {ContextServiceDefinition.ALL_REMAINING},
        cleared = {DiscoveredRecordingProvider.TYPE})
@ManagedExecutorDefinition(name = "java:module/concurrent/ContextRefExecutor",
        qualifiers = MyQualifier.class, context = "java:module/concurrent/ClearedContext")
@ManagedScheduledExecutorDefinition(name = "java:module/concurrent/ContextRefScheduled",
        qualifiers = OtherQualifier.class, context = "java:module/concurrent/ClearedContext")
@ManagedThreadFactoryDefinition(name = "java:module/concurrent/ContextRefThreadFactory",
        qualifiers = MyQualifier.class, context = "java:module/concurrent/ClearedContext")
public class ContextRefApplication {
}
