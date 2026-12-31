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
package io.vidocq.jakartaee.mansart.data.tests;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * MANSART-067 — mapped names written with double quotes, the Jakarta Persistence way to delimit one name: they
 * reach the database as they are written, quotes included, so their case and their space are kept.
 */
@Entity
@Table(name = "\"Delimited Items\"")
public class DelimitedItem {

    @Id @GeneratedValue
    private Long id;

    @Column(name = "\"Item Label\"", nullable = false, length = 200)
    private String label;

    public Long getId()               { return id; }
    public void setId(Long id)        { this.id = id; }
    public String getLabel()          { return label; }
    public void setLabel(String label) { this.label = label; }
}
