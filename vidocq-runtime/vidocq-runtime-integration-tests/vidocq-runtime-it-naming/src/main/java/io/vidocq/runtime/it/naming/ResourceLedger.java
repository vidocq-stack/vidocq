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
package io.vidocq.runtime.it.naming;

import jakarta.annotation.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import javax.sql.DataSource;

/**
 * A bean that reaches its pool through {@code @Resource}, as on an application server: the field with
 * {@code lookup} and the field with {@code name} denote the same {@code java:comp/env/jdbc/audit} name, and the
 * class-level reference binds {@code java:comp/env/jdbc/ledger} as a link to it.
 */
@ApplicationScoped
@Resource(name = "jdbc/ledger", lookup = "java:comp/env/jdbc/audit")
public class ResourceLedger {

    @Resource(lookup = "java:comp/env/jdbc/audit")
    private DataSource audit;

    @Resource(name = "jdbc/audit")
    private DataSource auditByName;

    /** An {@code <env-entry>} of {@code META-INF/web.xml}. */
    @Resource(name = "ledger/limit")
    private Integer limit;

    public DataSource audit() {
        return audit;
    }

    public DataSource auditByName() {
        return auditByName;
    }

    public Integer limit() {
        return limit;
    }
}
