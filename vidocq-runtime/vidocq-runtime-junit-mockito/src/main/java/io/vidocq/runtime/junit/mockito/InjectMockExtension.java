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
package io.vidocq.runtime.junit.mockito;

import io.vidocq.jakartaee.vauban.api.InstanceOverrides;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.CDI;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import org.mockito.Mockito;
import org.mockito.MockSettings;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/**
 * Before each test method, gives every {@link InjectMock} field a new mock and puts it behind the client proxies of
 * its bean; after the method, passed or failed, takes every mock away again, the last one first.
 */
public final class InjectMockExtension implements BeforeEachCallback, AfterEachCallback {

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(InjectMockExtension.class);
    private static final String HANDLES = "handles";
    private static final String NOT_IN_PROCESS = "the test class is not a bean of the application: @InjectMock needs"
            + " the in-process @VidocqTest, not @VidocqIntegrationTest or a plain test";

    @Override
    public void beforeEach(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(NAMESPACE);
        if (store.get(HANDLES) != null) {
            return; // also registered with @RegisterExtension: the fields are mocked once
        }
        Object testInstance = context.getRequiredTestInstance();
        List<Field> fields = AnnotationSupport.findAnnotatedFields(testInstance.getClass(), InjectMock.class);
        // In the store before the first override: whatever stops the loop, even an Error, afterEach closes them.
        Deque<InstanceOverrides.Handle> handles = new ArrayDeque<>();
        store.put(HANDLES, handles);
        try {
            for (Field field : fields) {
                handles.push(mock(testInstance, field));
            }
        } catch (RuntimeException failure) {
            RuntimeException closing = closeAll(handles);
            if (closing != null) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        @SuppressWarnings("unchecked")
        Deque<InstanceOverrides.Handle> handles = context.getStore(NAMESPACE).remove(HANDLES, Deque.class);
        RuntimeException closing = handles == null ? null : closeAll(handles);
        if (closing != null) {
            throw closing;
        }
    }

    private static InstanceOverrides.Handle mock(Object testInstance, Field field) {
        String name = field.getDeclaringClass().getSimpleName() + "." + field.getName();
        try {
            if (Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers())) {
                throw new IllegalStateException("the field must be neither static nor final");
            }
            BeanManager beanManager = beanManager();
            if (beanManager.getBeans(testInstance.getClass()).isEmpty()) {
                // Another class's application, still running in this JVM: its beans are not this test's.
                throw new IllegalStateException(NOT_IN_PROCESS);
            }
            if (!(beanManager instanceof InstanceOverrides overrides)) {
                throw new IllegalStateException("the application under test does not run on Vauban");
            }
            Bean<?> bean = beanManager.resolve(
                    beanManager.getBeans(field.getGenericType(), qualifiers(beanManager, field)));
            if (bean == null) {
                throw new IllegalStateException("no bean has the type " + field.getGenericType().getTypeName()
                        + " and the qualifiers of the field");
            }
            Object mock = newMock(overrides.overridableTypes(bean), name);
            InstanceOverrides.Handle handle = overrides.override(bean, mock);
            set(testInstance, field, mock, handle);
            return handle;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("@InjectMock " + name + ": " + failure.getMessage(), failure);
        }
    }

    /**
     * Sets the field through a private lookup: the in-process {@code @VidocqTest} opens the packages of the test
     * module to the class path, where this jar is. On a failure the override is closed.
     */
    private static void set(Object testInstance, Field field, Object mock, InstanceOverrides.Handle handle) {
        try {
            MethodHandles.privateLookupIn(field.getDeclaringClass(), MethodHandles.lookup())
                    .unreflectVarHandle(field)
                    .set(testInstance, mock);
        } catch (IllegalAccessException | RuntimeException failure) {
            handle.close();
            throw new IllegalStateException("cannot set the field: " + failure.getMessage(), failure);
        }
    }

    private static BeanManager beanManager() {
        try {
            return CDI.current().getBeanManager();
        } catch (IllegalStateException noContainer) {
            throw new IllegalStateException(NOT_IN_PROCESS, noContainer);
        }
    }

    private static Annotation[] qualifiers(BeanManager beanManager, Field field) {
        return Arrays.stream(field.getAnnotations())
                .filter(annotation -> beanManager.isQualifier(annotation.annotationType()))
                .toArray(Annotation[]::new);
    }

    private static Object newMock(List<Class<?>> types, String name) {
        MockSettings settings = Mockito.withSettings().name(name);
        if (types.size() > 1) {
            settings = settings.extraInterfaces(types.subList(1, types.size()).toArray(Class<?>[]::new));
        }
        return Mockito.mock(types.getFirst(), settings);
    }

    /** Closes every handle, the last one set first; gives the first failure, the others suppressed in it. */
    private static RuntimeException closeAll(Deque<InstanceOverrides.Handle> handles) {
        RuntimeException failure = null;
        while (!handles.isEmpty()) {
            try {
                handles.pop().close();
            } catch (RuntimeException closing) {
                if (failure == null) {
                    failure = closing;
                } else {
                    failure.addSuppressed(closing);
                }
            }
        }
        return failure;
    }
}
