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

import io.vidocq.jakartaee.vauban.core.extensions.internal.DeploymentFailures;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the failures of the phases go, one mapping for all of them (BUG-20261118-57): an exception an extension's
 * constructor, or its {@code @Discovery}, {@code @Enhancement}, {@code @Registration} or {@code @Synthesis} method,
 * throws is a definition error, as CDI 4.1 treats one of a {@code BeforeBeanDiscovery} (BUG-20261118-04), a
 * {@code ProcessAnnotatedType}, a {@code ProcessBean} or an {@code AfterBeanDiscovery} observer, the portable
 * events of the same phases. A {@code DeploymentException} it throws stays a deployment problem, one rule
 * everywhere: CDI 4.1 makes an invoker built for an invalid target method a deployment problem, which the invoker
 * factory throws, and the CDI TCK expects. An exception of
 * {@code @Validation}, as one of an {@code AfterDeploymentValidation} observer, and an error reported through
 * {@code Messages}, as its Javadoc says, are deployment problems. Each list of causes holds the exceptions behind
 * the errors of its kind, which the exception of the failed deployment carries (VAU-BCE-003).
 */
record PhaseFailures(List<String> definitionErrors, List<Throwable> definitionErrorCauses,
                     List<String> deploymentErrors, List<Throwable> deploymentErrorCauses) {

    PhaseFailures() {
        this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    /**
     * What an extension's constructor, or its {@code @Discovery}, {@code @Enhancement}, {@code @Registration} or
     * {@code @Synthesis} method threw.
     */
    void thrown(String error, Throwable cause) {
        if (cause instanceof jakarta.enterprise.inject.spi.DeploymentException) {
            deploymentProblem(error, cause);
        } else {
            definitionErrors.add(error);
            definitionErrorCauses.add(cause);
        }
    }

    /** What a {@code @Validation} method threw. */
    void deploymentProblem(String error, Throwable cause) {
        deploymentErrors.add(error);
        deploymentErrorCauses.add(cause);
    }

    /**
     * The errors a method reported through {@code Messages}, and the exceptions it reported, the causes of the
     * deployment problem (BUG-20261118-59).
     */
    void reported(VaubanMessages messages) {
        deploymentErrors.addAll(messages.getErrors());
        deploymentErrorCauses.addAll(messages.getExceptions());
    }

    /** Throws the {@code DefinitionException} of the definition errors, then the deployment problems'. */
    void failOnErrors() {
        DeploymentFailures.failOnDefinitionErrors(definitionErrors, definitionErrorCauses);
        DeploymentFailures.failOnDeploymentErrors(deploymentErrors, deploymentErrorCauses);
    }
}
