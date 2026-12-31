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
package io.vidocq.transport.chappe.http.archfixture;

import io.vidocq.transport.chappe.grpc.GrpcCall;
import io.vidocq.transport.chappe.grpc.GrpcHandler;

/**
 * A fixture of {@code ArchitectureRulesSelfTest}: a class of the transport's packages that reaches into a protocol,
 * which the layer rule forbids: the transport runs a protocol through its takeover interfaces only. Test code only.
 */
public final class TransportReachingIntoAProtocol {

    private TransportReachingIntoAProtocol() {}

    public static void serve(GrpcHandler handler, GrpcCall call) throws Exception {
        handler.handle(call);
    }
}
