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
package io.vidocq.jakartaee.foy.cdi.vauban;

import io.vidocq.jakartaee.foy.spi.cdi.CdiContextListeners;
import io.vidocq.jakartaee.vauban.api.ClientProxyClass;
import io.vidocq.jakartaee.vauban.api.Passivation;
import io.vidocq.jakartaee.vauban.core.container.VaubanBeanManager;
import io.vidocq.jakartaee.vauban.core.interceptor.InterceptedShape;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.servlet.ServletRequestListener;
import java.util.ArrayList;
import java.util.EventListener;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The servlet container's side of CDI when Foy runs on Vauban: a {@link VaubanWebContextsListener} that binds
 * each request's {@code HttpSession} to Vauban's session context ({@code vauban-webcontexts}) and ends the context
 * with the session (foy#21), and the bindings behind the {@code HttpServletRequest}, {@code HttpSession} and
 * {@code ServletContext} beans ({@link ServletBuiltInBeans}): {@link ServletContextBinding} for the deployment's
 * context, {@link ServletRequestBinding} for each request, once its request context is active. Around the import
 * of the sessions of a previous deployment (a Vidocq dev swap), the binding of Vauban's container that their CDI
 * state reads back into. Nothing for another CDI container.
 */
public final class VaubanCdiContextListeners implements CdiContextListeners {

    @Override
    public List<EventListener> listeners(BeanManager beanManager) {
        if (!(beanManager instanceof VaubanBeanManager)) {
            return List.of();
        }
        List<EventListener> listeners = new ArrayList<>();
        listeners.add(new VaubanWebContextsListener(beanManager));
        ServletContextBinding.of(beanManager).ifPresent(listeners::add);
        return List.copyOf(listeners);
    }

    @Override
    public List<ServletRequestListener> requestContextListeners(BeanManager beanManager) {
        if (!(beanManager instanceof VaubanBeanManager)) {
            return List.of();
        }
        return ServletRequestBinding.of(beanManager).<List<ServletRequestListener>>map(List::of).orElseGet(List::of);
    }

    /**
     * Binds Vauban's container as the importing one while the sessions of a previous deployment are read
     * ({@link Passivation#importInto}): their {@code @SessionScoped} instances, the client proxies and the injected
     * {@code Event}, {@code Instance}, {@code Provider} and {@code BeanManager} they hold read back as this
     * container's. Runs the import as is for another CDI container.
     */
    @Override
    public <T> T aroundSessionImport(BeanManager beanManager, Supplier<T> importer) {
        if (!(beanManager instanceof VaubanBeanManager)) {
            return CdiContextListeners.super.aroundSessionImport(beanManager, importer);
        }
        return Passivation.importInto(beanManager, importer);
    }

    /**
     * The bean class behind a client proxy Vauban generated ({@link ClientProxyClass}, Vauban's API for code that
     * reads the annotations of the class behind an object) or behind an intercepted subclass
     * ({@code <Bean>$$Intercepted}, {@link InterceptedShape#SUBCLASS_SUFFIX}); {@code runtime} itself for any other
     * class, an application subclass of a bean class that is no bean included, which Foy described by the bean class
     * above it (BUG-20261210-153). Nothing for another CDI container.
     */
    @Override
    public Optional<Class<?>> componentClass(BeanManager beanManager, Class<?> runtime) {
        if (!(beanManager instanceof VaubanBeanManager)) {
            return Optional.empty();
        }
        Optional<Class<?>> proxied = ClientProxyClass.beanClassOf(runtime);
        if (proxied.isPresent()) {
            return proxied;
        }
        Class<?> parent = runtime.getSuperclass();
        return Optional.of(parent != null && isInterceptedSubclass(runtime.getName(), parent.getName())
                ? parent : runtime);
    }

    /**
     * Whether {@code name} is the name Vauban gives the intercepted subclass of the class named {@code parentName}:
     * that name followed by {@link InterceptedShape#SUBCLASS_SUFFIX}, the one naming rule Vauban documents for it.
     */
    private static boolean isInterceptedSubclass(String name, String parentName) {
        String suffix = InterceptedShape.SUBCLASS_SUFFIX;
        return name.length() == parentName.length() + suffix.length()
                && name.startsWith(parentName) && name.endsWith(suffix);
    }
}
