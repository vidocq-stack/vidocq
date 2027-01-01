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
package io.vidocq.jakartaee.vauban.core.container;

import io.vidocq.jakartaee.vauban.core.bean.model.ObserverDescriptor;
import io.vidocq.jakartaee.vauban.core.extensions.SyntheticParamCodec;
import io.vidocq.jakartaee.vauban.core.extensions.VaubanSyntheticObserverBuilder;

import jakarta.enterprise.event.TransactionPhase;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The synthetic observers of a deployment, each registered once although several sources may hold it: the extensions
 * that run at this start, the record of those the build froze, and the metadata the processor wrote in each archive.
 * The same extension runs for several of them, and an event then reached its observer once per source
 * (BUG-20261205-73).
 */
final class SyntheticObservers {

    /** What tells an observer from another: all an extension can give one. */
    private record Signature(String eventType, String observerClass, Set<String> qualifiers, boolean async,
                             int priority, TransactionPhase transactionPhase, Map<String, String> params) {

        static Signature of(VaubanSyntheticObserverBuilder<?> observer) {
            var qualifiers = new HashSet<String>();
            observer.getQualifiers().forEach(qualifier -> qualifiers.add(SyntheticParamCodec.encodeAnnotation(qualifier)));
            var params = new HashMap<String, String>();
            // As the metadata writes them: a parameter given as a ClassInfo is read back as a Class
            observer.getParams().forEach((name, value) -> params.put(name, SyntheticParamCodec.encode(value)));
            return new Signature(SyntheticComponentRegistrar.typeName(observer.getEventTypeInfo()),
                    observer.getObserverClass().getName(), qualifiers, observer.isAsync(), observer.getPriority(),
                    observer.getTransactionPhase(), params);
        }
    }

    private final List<ObserverDescriptor> observers;
    private final Map<Signature, Integer> registered = new HashMap<>();

    /** @param observers the observers of the deployment, which the synthetic ones join */
    SyntheticObservers(List<ObserverDescriptor> observers) {
        this.observers = observers;
    }

    /**
     * Adds the observers of one source but those an earlier source gave. Two identical ones of one source are two
     * observers, which an extension registered on purpose: as many stay as the source that has the most of them holds.
     */
    void addAll(Iterable<VaubanSyntheticObserverBuilder<?>> source) {
        var inSource = new HashMap<Signature, Integer>();
        for (var observer : source) {
            var signature = Signature.of(observer);
            int occurrence = inSource.merge(signature, 1, Integer::sum);
            if (occurrence > registered.getOrDefault(signature, 0)) {
                registered.put(signature, occurrence);
                observers.add(SyntheticComponentRegistrar.buildSyntheticObserver(observer));
            }
        }
    }
}
