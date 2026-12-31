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
package io.vidocq.jakartaee.tassis.examples;

import io.vidocq.jakartaee.tassis.core.TassisConnectionFactory;

/**
 * Takes the broker to connect to from outside the code. Run with, for instance,
 * {@code -Dtassis.broker=orders -Dtassis.clientId=reader}: only the keys under
 * {@code tassis.} are read, so the system properties can be passed as they are.
 */
@SuppressWarnings({"java:S106", "java:S1172", "java:S2095"}) // an example: it prints to the console, main() has its fixed signature, and the program ends right after
public final class ConfiguredHello {

    private ConfiguredHello() {
    }

    public static void main(String[] args) {
        TassisConnectionFactory factory = TassisConnectionFactory.from(System.getProperties());

        System.out.println("connecting to " + factory.toUrl());
        System.out.println(SimplifiedHello.sendAndReceive(factory));
    }
}
