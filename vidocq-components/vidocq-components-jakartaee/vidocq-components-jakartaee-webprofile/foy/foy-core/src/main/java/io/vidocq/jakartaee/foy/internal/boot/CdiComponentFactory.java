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
package io.vidocq.jakartaee.foy.internal.boot;

import io.vidocq.jakartaee.foy.internal.listener.RequestContexts;
import io.vidocq.jakartaee.foy.spi.cdi.CdiContextListeners;
import io.vidocq.jakartaee.foy.spi.gen.AnnotatedEndpoint;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstance;
import io.vidocq.jakartaee.foy.spi.gen.WebComponentDescriptor;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.servlet.ServletException;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Creates a web component through CDI when its class is a bean of its own, and through {@code delegate} otherwise.
 * A servlet, filter or listener that {@code web.xml} declares, or that the application registers by its class
 * ({@code addServlet(String, Class)}, {@code createServlet}, ...), then gets its injection points as an annotated one
 * does, which {@link WebAppDiscovery} creates through CDI too (Servlet 6.1 §15.5, §4.4.3.5).
 *
 * <p>Only a bean whose class is exactly the component class is used: a lookup by type also matches the beans of its
 * subclasses. A class without such a bean, or with two, is created by {@code delegate}, without injection, as before.
 * Loading, visibility and descriptors are {@code delegate}'s; a proxy of a bean is described by its bean class
 * ({@link #componentClass}).</p>
 */
public final class CdiComponentFactory implements ComponentFactory {

    private final BeanManager beanManager;
    private final ComponentFactory delegate;
    private final List<CdiContextListeners> adapters;
    private final RequestContexts requestContexts;

    /**
     * @param beanManager the container the beans come from
     * @param delegate    loads the classes, reads their descriptors and creates the components that are no bean
     */
    public CdiComponentFactory(BeanManager beanManager, ComponentFactory delegate) {
        this(beanManager, delegate, List.of());
    }

    /**
     * @param beanManager the container the beans come from
     * @param delegate    loads the classes, reads their descriptors and creates the components that are no bean
     * @param adapters    the CDI adapters, asked first which classes the container generated ({@link #componentClass})
     */
    public CdiComponentFactory(BeanManager beanManager, ComponentFactory delegate, List<CdiContextListeners> adapters) {
        this.beanManager = Objects.requireNonNull(beanManager, "beanManager");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.adapters = List.copyOf(adapters);
        this.requestContexts = new RequestContexts(beanManager);
    }

    @Override
    public Class<?> load(String className) throws ClassNotFoundException, ServletException {
        return delegate.load(className);
    }

    @Override
    public <T> T newInstance(Class<T> type) throws ServletException {
        Bean<?> bean = ownBean(type);
        return bean == null ? delegate.newInstance(type)
                : reference(bean, type, beanManager.createCreationalContext(bean));
    }

    /**
     * As {@link #newInstance}; the destruction of a {@code @Dependent} bean releases the creational context, which
     * destroys the bean and its dependent objects. The instance of another scope belongs to its context, and its
     * destruction does nothing: the dependent objects of a {@code @Singleton} this call created are in the creational
     * context too, and serve the next callers.
     */
    @Override
    public <T> ComponentInstance<T> createInstance(Class<T> type) throws ServletException {
        Bean<?> bean = ownBean(type);
        if (bean == null) {
            return delegate.createInstance(type);
        }
        CreationalContext<?> creation = beanManager.createCreationalContext(bean);
        T instance;
        try {
            instance = reference(bean, type, creation);
        } catch (ServletException e) {
            // The dependent objects created before the failure.
            creation.release();
            throw e;
        }
        return bean.getScope() == Dependent.class ? new ComponentInstance<>(instance, creation::release)
                : ComponentInstance.of(instance);
    }

    private <T> T reference(Bean<?> bean, Class<T> type, CreationalContext<?> creation) throws ServletException {
        try {
            return type.cast(beanManager.getReference(bean, type, creation));
        } catch (RuntimeException e) {
            throw new ServletException("cannot create " + type.getName() + " through CDI: " + e, e);
        }
    }

    @Override
    public void inRequestContext(Runnable callback) {
        requestContexts.run(callback);
    }

    @Override
    public boolean isVisible(Class<?> type) {
        return delegate.isVisible(type);
    }

    @Override
    public WebComponentDescriptor descriptor(Class<?> type) {
        return delegate.descriptor(type);
    }

    @Override
    public Optional<AnnotatedEndpoint> annotatedEndpoint(Class<?> type) {
        return delegate.annotatedEndpoint(type);
    }

    /**
     * The class {@code runtime} stands for. First the answer of the adapter of the container
     * ({@link CdiContextListeners#componentClass}), which knows the classes the container generated: the bean class
     * behind a client proxy or an intercepted subclass, {@code runtime} itself for any other class, an application
     * subclass that is no bean included (BUG-20261210-153). Without one, the nearest class, from {@code runtime} up its
     * superclasses, that has beans of its own, one or several: the bean class behind a client proxy or an intercepted
     * subclass the container generated, which has no bean and declares no annotation of its own (BUG-20261210-113);
     * the delegate's answer when there is none. The walk stops at the first class with a bean, even two: a class above
     * it would describe it by annotations that are not its own. No container-neutral mark tells a generated proxy from
     * an application subclass that is no bean, so, without an adapter, such a subclass is described by the bean class
     * above it too.
     */
    @Override
    public Class<?> componentClass(Class<?> runtime) {
        for (CdiContextListeners adapter : adapters) {
            Optional<Class<?>> known = adapter.componentClass(beanManager, runtime);
            if (known.isPresent()) return known.get();
        }
        Class<?> type = runtime;
        while (type != null && type != Object.class && !hasOwnBean(type)) {
            type = type.getSuperclass();
        }
        return type == null || type == Object.class ? delegate.componentClass(runtime) : type;
    }

    /** Whether a bean, one or several, has {@code type} as its class. */
    private boolean hasOwnBean(Class<?> type) {
        for (Bean<?> bean : beanManager.getBeans(type, Any.Literal.INSTANCE)) {
            if (bean.getBeanClass() == type) {
                return true;
            }
        }
        return false;
    }

    /** The only bean whose class is {@code type}, or {@code null}. */
    private Bean<?> ownBean(Class<?> type) {
        Bean<?> own = null;
        for (Bean<?> bean : beanManager.getBeans(type, Any.Literal.INSTANCE)) {
            if (bean.getBeanClass() == type) {
                if (own != null) {
                    return null;
                }
                own = bean;
            }
        }
        return own;
    }
}
