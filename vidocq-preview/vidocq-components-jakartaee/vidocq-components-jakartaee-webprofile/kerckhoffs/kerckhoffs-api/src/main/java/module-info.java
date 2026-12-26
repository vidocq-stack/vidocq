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

/**
 * Kerckhoffs public SPI: the caller identity of a thread ({@link CallerContext}),
 * for the containers that run work on a thread other than the request thread —
 * managed executors, {@code @Asynchronous} (Jakarta Concurrency, huygens PLAN.md H6).
 * No dependency but java.base, so a consumer adapts to it without dragging the
 * security implementation graph.
 */
module io.vidocq.kerckhoffs.api {
    exports io.vidocq.kerckhoffs.api;
}
