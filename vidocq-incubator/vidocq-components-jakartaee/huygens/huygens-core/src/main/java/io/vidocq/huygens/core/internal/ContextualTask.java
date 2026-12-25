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
package io.vidocq.huygens.core.internal;

import java.util.concurrent.Callable;
import java.util.concurrent.Flow;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Marker for actions that already carry a captured context ("pre-contextualized"
 * actions, created by {@code ContextService}). The managed executor does not capture
 * again around them — the spec lets a pre-contextualized action keep its own context —
 * and {@code ContextService.currentContextExecutor()} refuses them with
 * {@link IllegalArgumentException}, as its javadoc requires.
 */
interface ContextualTask {
}

interface ContextualRunnable extends Runnable, ContextualTask {
}

interface ContextualCallable<T> extends Callable<T>, ContextualTask {
}

interface ContextualSupplier<T> extends Supplier<T>, ContextualTask {
}

interface ContextualConsumer<T> extends Consumer<T>, ContextualTask {
}

interface ContextualBiConsumer<T, U> extends BiConsumer<T, U>, ContextualTask {
}

interface ContextualFunction<T, R> extends Function<T, R>, ContextualTask {
}

interface ContextualBiFunction<T, U, R> extends BiFunction<T, U, R>, ContextualTask {
}

interface ContextualSubscriber<T> extends Flow.Subscriber<T>, ContextualTask {
}

interface ContextualProcessor<T, R> extends Flow.Processor<T, R>, ContextualTask {
}
