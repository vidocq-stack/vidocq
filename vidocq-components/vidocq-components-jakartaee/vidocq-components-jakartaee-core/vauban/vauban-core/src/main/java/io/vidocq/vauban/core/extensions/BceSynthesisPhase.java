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
package io.vidocq.vauban.core.extensions;

import jakarta.enterprise.inject.build.compatible.spi.Messages;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;

import java.lang.reflect.Method;
import java.util.List;

import static io.vidocq.vauban.core.extensions.ExtensionReflection.getDeclaredMethodsSafe;
import static io.vidocq.vauban.core.extensions.ExtensionReflection.makeAccessibleSafe;
import static io.vidocq.vauban.core.extensions.ExtensionReflection.phaseError;
import static io.vidocq.vauban.core.extensions.ExtensionReflection.unwrapped;

/**
 * The {@code @Synthesis} phase of the build compatible extensions, CDI 4.1 chapter 28: the synthetic beans and
 * observers each method adds.
 */
final class BceSynthesisPhase {

    private BceSynthesisPhase() {
        // Static phase, nothing to instantiate.
    }

    record SynthesisResult(
            List<VaubanSyntheticBeanBuilder<?>> beans,
            List<VaubanSyntheticObserverBuilder<?>> observers
    ) {}

    @SuppressWarnings("java:S3011") // CDI spec requires reflective access
    static SynthesisResult run(Object bce, Class<?> bceClass,
                                VaubanTypes types,
                                PhaseFailures failures) {
        var components = new VaubanSyntheticComponents();

        for (var method : getDeclaredMethodsSafe(bceClass)) {
            var synthesis = method.getAnnotation(Synthesis.class);
            if (synthesis == null) continue;

            makeAccessibleSafe(method);

            // The Messages the Javadoc of @Synthesis lists: it was null (BUG-20261118-23).
            var messages = new VaubanMessages();
            var args = resolveSynthesisArgs(method, components, messages, types);

            try {
                method.invoke(bce, args);
            } catch (Exception e) {
                var thrown = unwrapped(e);
                failures.thrown(phaseError("@Synthesis", method, thrown), thrown);
            }
            failures.reported(messages);
        }

        return new SynthesisResult(components.getBeanDefinitions(), components.getObserverDefinitions());
    }

    private static Object[] resolveSynthesisArgs(Method method, VaubanSyntheticComponents components,
                                                  VaubanMessages messages, VaubanTypes types) {
        var params = method.getParameters();
        var args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            var paramType = params[i].getType();
            if (SyntheticComponents.class.isAssignableFrom(paramType)) {
                args[i] = components;
            } else if (Messages.class.isAssignableFrom(paramType)) {
                args[i] = messages;
            } else if (jakarta.enterprise.inject.build.compatible.spi.Types.class.isAssignableFrom(paramType)) {
                args[i] = types;
            }
        }
        return args;
    }
}
