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
package io.vidocq.runtime.extensions.jakartaee.web.huygens.concurrency;

import io.vidocq.huygens.cdi.vauban.HuygensBindingLiteral;
import io.vidocq.huygens.cdi.vauban.HuygensDefinitions;
import io.vidocq.huygens.cdi.vauban.HuygensDefinitionsCreator;
import io.vidocq.vauban.naming.Binder;
import io.vidocq.vauban.naming.JndiBindings;
import io.vidocq.vauban.naming.JndiTarget;
import jakarta.enterprise.concurrent.ContextService;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import java.lang.annotation.Annotation;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * The JNDI names of the application's managed resource definitions
 * ({@code @ManagedExecutorDefinition}, {@code @ManagedScheduledExecutorDefinition},
 * {@code @ContextServiceDefinition}, {@code @ManagedThreadFactoryDefinition}), bound
 * to the beans the Huygens build compatible extension produces (PLAN.md point 2):
 * a component that declares {@code @ManagedExecutorDefinition(name =
 * "java:module/concurrent/orders")} on its class looks up
 * {@code java:module/concurrent/orders} and gets that definition's executor.
 *
 * <p>A name that starts with {@code java:} is bound as it is, any other under
 * {@code java:comp/env/} (pattern: PersistenceNames). A definition with qualifiers is
 * bound to its bean through those qualifiers; a JNDI-only definition — no qualifiers,
 * so no injection point can match its bean — through the internal
 * {@link HuygensBindingLiteral} of its name. A name is bound only when the container
 * has a bean of its target, so an application whose definitions produced no bean
 * declares nothing that fails its start.
 *
 * <p>The names are answered only when the application has the naming extension, which
 * asks this bean for them; otherwise nothing looks them up. {@code @Dependent}: the
 * naming service destroys it once it has bound the names.
 */
@Dependent
public class DefinitionNames implements JndiBindings {

    private static final String ENVIRONMENT = "java:comp/env/";

    /** The managed resource type of each definition kind. */
    static final Map<String, Class<?>> TYPES = Map.of(
            HuygensDefinitionsCreator.EXECUTOR, ManagedExecutorService.class,
            HuygensDefinitionsCreator.SCHEDULED, ManagedScheduledExecutorService.class,
            HuygensDefinitionsCreator.CONTEXT, ContextService.class,
            HuygensDefinitionsCreator.THREAD_FACTORY, ManagedThreadFactory.class);

    private final List<HuygensDefinitions.Definition> definitions;
    private final Predicate<JndiTarget.Bean> resolvable;
    private final QualifierInstances qualifiers;

    /**
     * The definitions the Huygens extension listed, bound when their bean resolves.
     *
     * @param parts the listings, one for each part of the deployment that declares definitions
     * @param beanManager the running container
     * @throws IllegalStateException when two parts give one name to different definitions
     */
    @Inject
    public DefinitionNames(Instance<HuygensDefinitions> parts, BeanManager beanManager) {
        this(merged(parts),
                bean -> !beanManager.getBeans(bean.type(), bean.qualifiers().toArray(Annotation[]::new)).isEmpty(),
                new QualifierInstances());
    }

    DefinitionNames(List<HuygensDefinitions.Definition> definitions, Predicate<JndiTarget.Bean> resolvable,
            QualifierInstances qualifiers) {
        this.definitions = definitions;
        this.resolvable = resolvable;
        this.qualifiers = qualifiers;
    }

    /** The definitions of every part, each name once. */
    private static List<HuygensDefinitions.Definition> merged(Iterable<HuygensDefinitions> parts) {
        Map<String, HuygensDefinitions.Definition> byName = new TreeMap<>();
        for (HuygensDefinitions part : parts) {
            for (HuygensDefinitions.Definition definition : part.definitions()) {
                HuygensDefinitions.Definition known = byName.putIfAbsent(definition.name(), definition);
                if (known != null && !known.equals(definition)) {
                    throw new IllegalStateException("The concurrency definition " + definition.name()
                            + " is declared twice, for two resources: " + known + " and " + definition);
                }
            }
        }
        return List.copyOf(byName.values());
    }

    @Override
    public void bind(Binder binder) {
        for (HuygensDefinitions.Definition definition : definitions) {
            Class<?> type = TYPES.get(definition.kind());
            if (type == null) {
                throw new IllegalStateException("unknown kind '" + definition.kind() + "' of the concurrency definition "
                        + definition.name());
            }
            Set<Annotation> targets = definition.qualifiers().isEmpty()
                    ? Set.of(new HuygensBindingLiteral(definition.name()))
                    : qualifiers.instances(definition.qualifiers());
            var target = new JndiTarget.Bean(type, targets,
                    type.getName() + " of the concurrency definition " + definition.name());
            if (resolvable.test(target)) {
                String name = definition.name().startsWith("java:") ? definition.name() : ENVIRONMENT + definition.name();
                binder.bind(name, target);
            }
        }
    }
}
