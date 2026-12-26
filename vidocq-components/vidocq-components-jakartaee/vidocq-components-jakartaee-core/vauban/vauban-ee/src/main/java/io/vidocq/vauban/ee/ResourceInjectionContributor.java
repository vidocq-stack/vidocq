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
package io.vidocq.vauban.ee;

import io.vidocq.vauban.api.InjectionContributor;
import jakarta.annotation.Resource;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The {@code @Resource} injection of the Jakarta EE layer: every bean instance created by
 * vauban-core goes through this contributor (the {@link InjectionContributor} hook), which
 * injects its {@code @Resource} fields and single-argument methods after the {@code @Inject}
 * members and before {@code @PostConstruct}.
 *
 * <p>Resolution follows the Common Annotations rules, in order:
 * <ol>
 *   <li>{@code lookup()} — a JNDI name, resolved as-is;</li>
 *   <li>{@code name()} — tried as-is, then under {@code java:comp/env/};</li>
 *   <li>the member type — the well-known platform names ({@code java:comp/UserTransaction},
 *   the default concurrency resources, …), then a single bean of that type in the running
 *   container.</li>
 * </ol>
 *
 * <p>A {@code lookup()} or {@code name()} that resolves to nothing fails loudly
 * ({@link IllegalStateException} naming the resource); a type that matches nothing leaves the
 * member unset. Static members are skipped, superclass members are injected first, and the
 * scanned members are cached per class.
 *
 * <p>Known limitation of this first version: the members are set by reflection, which on the
 * strict module path needs the application module to open its package to this module. The
 * generated-injector path (the APT writing the injection plan next to the bean, like
 * {@code IndexCreationPlans} does for {@code @Inject}) is the follow-up.
 */
public final class ResourceInjectionContributor implements InjectionContributor {

    /** The platform resources a member type resolves to when no name is given. */
    private static final Map<String, String> WELL_KNOWN_NAMES = Map.of(
            "jakarta.transaction.UserTransaction", "java:comp/UserTransaction",
            "jakarta.transaction.TransactionSynchronizationRegistry", "java:comp/TransactionSynchronizationRegistry",
            "javax.sql.DataSource", "java:comp/DefaultDataSource",
            "jakarta.enterprise.concurrent.ContextService", "java:comp/DefaultContextService",
            "jakarta.enterprise.concurrent.ManagedExecutorService", "java:comp/DefaultManagedExecutorService",
            "jakarta.enterprise.concurrent.ManagedScheduledExecutorService", "java:comp/DefaultManagedScheduledExecutorService",
            "jakarta.enterprise.concurrent.ManagedThreadFactory", "java:comp/DefaultManagedThreadFactory");

    /** The {@code @Resource} members of a class hierarchy, superclass first, cached per class. */
    private static final ClassValue<List<Member>> MEMBERS = new ClassValue<>() {
        @Override
        protected List<Member> computeValue(Class<?> type) {
            return scan(type);
        }
    };

    /** A field or a single-argument method carrying {@code @Resource}. */
    private record Member(java.lang.reflect.Member member, Resource resource, Class<?> type) {
        boolean isField() {
            return member instanceof Field;
        }
    }

    @Override
    @SuppressWarnings("java:S3011") // the EE layer must set fields on application classes; the
    // generated-injector follow-up (the APT writing the plan next to the bean) removes this reflection
    public void contribute(Object instance, Class<?> beanClass) {
        for (Member member : MEMBERS.get(beanClass)) {
            Object value = resolve(member.resource(), member.type());
            if (value == null) {
                continue;
            }
            try {
                if (member.isField()) {
                    Field field = (Field) member.member();
                    field.setAccessible(true);
                    field.set(instance, value);
                } else {
                    Method method = (Method) member.member();
                    method.setAccessible(true);
                    method.invoke(instance, value);
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("cannot inject @Resource member " + member.member() + " of "
                        + beanClass.getName(), e);
            }
        }
    }

    /**
     * The value of one {@code @Resource} member, or {@code null} when a type-based resolution
     * finds nothing (the member is then left unset).
     */
    private static Object resolve(Resource resource, Class<?> type) {
        if (!resource.lookup().isEmpty()) {
            return jndiLookup(resource.lookup());
        }
        if (!resource.name().isEmpty()) {
            Object value = tryJndiLookup(resource.name());
            if (value == null) {
                value = tryJndiLookup("java:comp/env/" + resource.name());
            }
            if (value == null) {
                throw new IllegalStateException("@Resource name '" + resource.name() + "' of type "
                        + type.getName() + " is bound to nothing");
            }
            return value;
        }
        String wellKnown = WELL_KNOWN_NAMES.get(type.getName());
        if (wellKnown != null) {
            Object value = tryJndiLookup(wellKnown);
            if (value == null) {
                value = cdiBean(type);
            }
            if (value == null) {
                throw new IllegalStateException("@Resource type " + type.getName() + " resolves to '"
                        + wellKnown + "', which is bound to nothing");
            }
            return value;
        }
        return cdiBean(type);
    }

    /** A JNDI lookup that must succeed: an unbound name is a loud failure. */
    private static Object jndiLookup(String name) {
        Object value = tryJndiLookup(name);
        if (value == null) {
            throw new IllegalStateException("@Resource lookup '" + name + "' is bound to nothing");
        }
        return value;
    }

    // A JNDI lookup that may fail: {@code null} when the name is unbound or no factory is installed.
    private static Object tryJndiLookup(String name) {
        try {
            return new InitialContext().lookup(name);
        } catch (NamingException | RuntimeException _) {
            return null;
        }
    }

    /** A single bean of the type in the running container, or {@code null} when there is none. */
    private static Object cdiBean(Class<?> type) {
        try {
            var cdi = jakarta.enterprise.inject.spi.CDI.current();
            var beans = cdi.getBeanManager().getBeans(type);
            if (beans.size() != 1) {
                return null;
            }
            var bean = cdi.getBeanManager().resolve(beans);
            return cdi.getBeanManager().getReference(bean, type, cdi.getBeanManager().createCreationalContext(bean));
        } catch (RuntimeException _) {
            // no running container (plain unit test): nothing to resolve against
            return null;
        }
    }

    /** The {@code @Resource} members of the hierarchy, superclass first, fields before methods. */
    private static List<Member> scan(Class<?> beanClass) {
        var hierarchy = new ArrayList<Class<?>>();
        for (Class<?> c = beanClass; c != null && c != Object.class; c = c.getSuperclass()) {
            hierarchy.addFirst(c);
        }
        var members = new ArrayList<Member>();
        for (Class<?> c : hierarchy) {
            for (Field field : c.getDeclaredFields()) {
                Resource resource = field.getAnnotation(Resource.class);
                if (resource != null && !Modifier.isStatic(field.getModifiers())) {
                    members.add(new Member(field, resource, field.getType()));
                }
            }
            for (Method method : c.getDeclaredMethods()) {
                Resource resource = method.getAnnotation(Resource.class);
                if (resource != null && !Modifier.isStatic(method.getModifiers())
                        && method.getParameterCount() == 1) {
                    members.add(new Member(method, resource, method.getParameterTypes()[0]));
                }
            }
        }
        return List.copyOf(members);
    }
}
