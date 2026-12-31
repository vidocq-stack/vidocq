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
package io.vidocq.jakartaee.mansart.data.core;

import io.vidocq.jakartaee.mansart.data.dialect.EntityModel;

import java.lang.reflect.Field;

/**
 * M8-3 — central lookup of {@link EntityModel} by entity class. Resolution order:
 * <ol>
 *   <li>Compile-time generated metamodel: {@code <pkg>._<EntitySimpleName>.$MODEL} static.</li>
 *   <li>Fallback to {@link RuntimeEntityModelBuilder#build(Class)} for entities whose owning
 *       module didn't run APT (TCK harness, ad-hoc tests).</li>
 * </ol>
 *
 * <p>Used by {@link JdqlExecutor} and {@link io.vidocq.jakartaee.mansart.data.core.MethodNamePathResolver}
 * when resolving JDQL/method-name path expressions ({@code book.author.name}) — the dialect
 * needs the target table name and PK column to materialise the JOIN clause. Public through
 * {@link #of(Class)} only, for tools that show what Mansart knows, such as the Vidocq dev console.
 *
 * <p>Cached per-class. Thread-safe.
 */
public final class EntityModels {

    private EntityModels() {}

    /**
     * One model per class, kept with the class itself rather than in a map: a class whose loader is dropped, such as
     * the entities of an application layer a dev reload replaces, takes its model with it instead of staying
     * reachable from here.
     */
    private static final ClassValue<EntityModel<?>> CACHE = new ClassValue<>() {
        @Override
        protected EntityModel<?> computeValue(Class<?> entityType) {
            return resolve(entityType);
        }
    };

    /**
     * The model Mansart uses for {@code entityType}: its generated metamodel, or one built at run time.
     *
     * <p>The generated {@code <pkg>._<EntitySimpleName>.$MODEL} wins; without it (no such class, or a
     * {@code _<EntitySimpleName>} metamodel another tool wrote, with no {@code $MODEL}), the model is built from the
     * class's fields and its {@code jakarta.persistence} mapping annotations, read by name. The model is cached with
     * the class: a second call returns the same instance, and the model goes away with the class's loader.
     *
     * <p>The model's attributes carry the {@link java.lang.invoke.MethodHandle getter and setter} Mansart reads and
     * writes the entity's fields with, built with a lookup the entity's package opens to Mansart; the generated
     * {@code $MODEL} is public and carries the same. A tool may use them as Mansart does: the Vidocq dev console
     * reads the model to describe the entity and, in a {@code dev} launch, reads and builds with those handles the
     * entities of the repository methods a developer runs from it. It never changes the model.
     *
     * @param entityType the entity class
     * @param <E>        the entity type
     * @return its model, never {@code null}
     * @throws MansartDataException when Mansart cannot map {@code entityType}: no id field, no no-arg constructor,
     *                              a package not open to {@code io.vidocq.jakartaee.mansart.data.core}, or a generated
     *                              metamodel whose {@code $MODEL} field cannot be read; the initialisation of a
     *                              generated metamodel may also throw its own error
     */
    public static <E> EntityModel<E> of(Class<E> entityType) {
        return lookup(entityType);
    }

    /** The model of {@code entityType}, built once (the cache maps each entity class to its own model). */
    @SuppressWarnings("unchecked")
    static <E> EntityModel<E> lookup(Class<E> entityType) {
        return (EntityModel<E>) CACHE.get(entityType);
    }

    private static EntityModel<?> resolve(Class<?> entityType) {
        // Try the generated _<EntitySimpleName> class first.
        String pkg = entityType.getPackageName();
        EntityModel<?> fromProvider = Generated.model(entityType);
        if (fromProvider != null) {
            return fromProvider;
        }
        // _Book for shop.Book, _Library_Shelf for the nested shop.Library$Shelf: the binary name with _ where it
        // has $, as mansart-data-processor names it (MANSART-050).
        String binary = entityType.getName().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        String generatedName = pkg + (pkg.isEmpty() ? "" : ".") + "_" + binary.replace('$', '_');
        try {
            Class<?> meta = Class.forName(generatedName, true, entityType.getClassLoader());
            Field model = meta.getField("$MODEL");
            if (model.get(null) instanceof EntityModel<?> generated) return generated;
            // MANSART-028: a $MODEL of another type is not Mansart's either.
        } catch (ClassNotFoundException | NoSuchFieldException _) {
            // No metamodel, or a Jakarta Data static metamodel Mansart did not generate (written by hand or by
            // another processor, which shares the _Entity name): the model is built at run time.
        } catch (IllegalAccessException e) {
            throw new MansartDataException(
                    "Generated metamodel " + generatedName + " has an inaccessible $MODEL field", e);
        }
        return RuntimeEntityModelBuilder.build(entityType);
    }
}
