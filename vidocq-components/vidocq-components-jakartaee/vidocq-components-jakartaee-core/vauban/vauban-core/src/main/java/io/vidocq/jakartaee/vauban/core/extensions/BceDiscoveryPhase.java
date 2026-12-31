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
package io.vidocq.jakartaee.vauban.core.extensions;

import io.vidocq.jakartaee.vauban.core.extensions.BceProcessor.DiscoveryResult;
import io.vidocq.jakartaee.vauban.core.langmodel.IndexLookup;
import jakarta.enterprise.inject.build.compatible.spi.Discovery;
import jakarta.enterprise.inject.build.compatible.spi.MetaAnnotations;
import jakarta.enterprise.inject.build.compatible.spi.ScannedClasses;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;

import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.getDeclaredMethodsSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.instantiateBce;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.makeAccessibleSafe;
import static io.vidocq.jakartaee.vauban.core.extensions.ExtensionReflection.unwrapped;

/**
 * The {@code @Discovery} phase of the build compatible extensions, CDI 4.1 chapter 28: what {@link BceProcessor}
 * {@code processDiscovery} runs.
 */
final class BceDiscoveryPhase {

    private BceDiscoveryPhase() {
        // Static phase, nothing to instantiate.
    }

    @SuppressWarnings("java:S3011") // CDI spec requires reflective access
    static DiscoveryResult run(List<Class<?>> bceClasses, IndexLookup lookup) {
        var metaAnnotations = new VaubanMetaAnnotations(lookup);
        var scannedClasses = new VaubanScannedClasses();
        var bceInstances = new LinkedHashMap<Class<?>, Object>();
        var failures = new PhaseFailures();

        for (var bceClass : bceClasses) {
            try {
                ExtensionAsks.<Exception>of(bceClass, () -> {
                    var bce = instantiateBce(bceClass);
                    bceInstances.put(bceClass, bce);
                    for (var method : getDeclaredMethodsSafe(bceClass)) {
                        if (method.getAnnotation(Discovery.class) != null
                                && ExtensionMethodValidator.validDiscoveryMethod(bceClass, method,
                                        failures.deploymentErrors())) {
                            invokeDiscovery(method, bce, metaAnnotations, scannedClasses, failures);
                        }
                    }
                });
            } catch (Exception e) {
                // The constructor runs here: a DeploymentException of either stays a deployment problem, as in the
                // other phases (BUG-20261118-57)
                var cause = unwrapped(e);
                failures.thrown("@Discovery of " + bceClass.getName() + " failed: " + cause, cause);
            }
        }

        return new DiscoveryResult(metaAnnotations, scannedClasses, bceInstances, failures.definitionErrors(),
                failures.definitionErrorCauses(), failures.deploymentErrors(), failures.deploymentErrorCauses());
    }

    /**
     * Calls the {@code @Discovery} {@code method}, whose parameter types {@link ExtensionMethodValidator} checked, with
     * the phase's arguments; the errors and exceptions it reports through {@code Messages} join {@code failures}, the
     * deployment problems of the phase.
     */
    private static void invokeDiscovery(Method method, Object bce, MetaAnnotations metaAnnotations,
                                        ScannedClasses scannedClasses, PhaseFailures failures)
            throws ReflectiveOperationException {
        makeAccessibleSafe(method);
        var messages = new VaubanMessages();
        var params = method.getParameterTypes();
        var args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            if (MetaAnnotations.class.isAssignableFrom(params[i])) {
                args[i] = metaAnnotations;
            } else if (ScannedClasses.class.isAssignableFrom(params[i])) {
                args[i] = scannedClasses;
            } else {
                args[i] = messages;
            }
        }
        method.invoke(bce, args);
        failures.reported(messages);
    }
}
