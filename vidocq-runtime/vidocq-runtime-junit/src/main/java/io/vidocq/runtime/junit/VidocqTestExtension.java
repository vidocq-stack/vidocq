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
package io.vidocq.runtime.junit;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.extension.TestInstanceFactory;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreDestroyCallback;

import java.net.URI;

/**
 * The extension of {@link VidocqTest}: starts the application of the class's configuration in the test JVM, unless
 * it runs already; gives JUnit the container's bean as the test instance; resolves {@link VidocqApplication} and
 * {@link VidocqUrl} parameters. The application stops when the test session ends.
 */
public final class VidocqTestExtension implements BeforeAllCallback, AfterAllCallback, TestInstanceFactory,
        TestInstancePreDestroyCallback, ParameterResolver {

    @Override
    public void beforeAll(ExtensionContext context) {
        InProcessApplications.ensure(context.getRequiredTestClass());
    }

    @Override
    public void afterAll(ExtensionContext context) {
        InProcessApplications.afterClass();
    }

    @Override
    public void preDestroyTestInstance(ExtensionContext context) {
        context.getTestInstance().ifPresent(
                instance -> InProcessApplications.destroy(context.getRequiredTestClass(), instance));
    }

    @Override
    public Object createTestInstance(TestInstanceFactoryContext factoryContext, ExtensionContext context) {
        Class<?> testClass = factoryContext.getTestClass();
        InProcessApplications.ensure(testClass);
        return InProcessApplications.instance(testClass);
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        Class<?> type = parameter.getParameter().getType();
        return type == VidocqApplication.class
                || (parameter.isAnnotated(VidocqUrl.class) && (type == URI.class || type == String.class));
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        VidocqApplication application = InProcessApplications.ensure(context.getRequiredTestClass()).application();
        Class<?> type = parameter.getParameter().getType();
        if (type == VidocqApplication.class) {
            return application;
        }
        URI url = application.url();
        if (url == null) {
            throw new IllegalStateException("The application of " + context.getRequiredTestClass().getName()
                    + " has no default HTTP listener: no Chappe extension, or vidocq.chappe.listener.default is off.");
        }
        // supportsParameter took a @VidocqUrl URI or String only.
        return type == URI.class ? url : url.toString();
    }
}
