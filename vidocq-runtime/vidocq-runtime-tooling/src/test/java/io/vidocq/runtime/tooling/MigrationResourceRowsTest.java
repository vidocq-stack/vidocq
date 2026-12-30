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
package io.vidocq.runtime.tooling;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code vidocq migrate analyze} says of the resource annotations of a server application is what the runtime
 * does with them: the {@code naming} extension injects {@code @Resource}, and the pool extension creates the pool of a
 * {@code @DataSourceDefinition}. These rows are judgement rows: {@link MigrationGuidesTest} compares only the rows of
 * kind {@code feature} with the guides, so this test keeps them in step with the extensions that deliver them.
 */
class MigrationResourceRowsTest {

    private static final List<String> SERVERS = List.of("open-liberty", "glassfish", "wildfly");
    private static final String RESOURCE = "jakarta.annotation.Resource";
    private static final List<String> DATA_SOURCE_DEFINITIONS = List.of(
            "jakarta.annotation.sql.DataSourceDefinition", "jakarta.annotation.sql.DataSourceDefinitions");
    private static final String NAMING = "naming";
    private static final String POOL = "pool-mansart";

    @Test
    void theCatalogSaysTheNamingExtensionInjectsResources() {
        String description = KnownExtensions.byId(NAMING).orElseThrow().description();

        assertTrue(description.contains("@Resource"), description);
        assertTrue(description.contains("web.xml"), description);
    }

    @Test
    void theResourceRowOfEachServerNamesTheNamingExtension() {
        assertTrue(KnownExtensions.byId(NAMING).isPresent(), "no extension " + NAMING + " in the catalog");
        List<String> wrong = new ArrayList<>();
        for (String server : SERVERS) {
            MigrationRule rule = rule(server, RESOURCE);
            if (!rule.vidocq().contains("`" + NAMING + "`")) {
                wrong.add(server + ": " + rule.vidocq());
            }
        }
        assertEquals(List.of(), wrong);
    }

    /** The field stays {@code null} only without the extension: with it, it is injected or the start stops. */
    @Test
    void noResourceRowSaysTheFieldStaysNullWithTheNamingExtension() {
        List<String> wrong = new ArrayList<>();
        for (String server : SERVERS) {
            MigrationRule rule = rule(server, RESOURCE);
            String text = (rule.vidocq() + " " + rule.note()).toLowerCase(Locale.ROOT);
            if (text.contains("stays `null`") && !text.contains("without the `" + NAMING + "` extension")) {
                wrong.add(server + ": " + rule.vidocq() + " | " + rule.note());
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void eachServerHasARowForTheDataSourceDefinitionsThatNamesThePoolExtension() {
        assertTrue(KnownExtensions.byId(POOL).isPresent(), "no extension " + POOL + " in the catalog");
        List<String> wrong = new ArrayList<>();
        for (String server : SERVERS) {
            for (String annotation : DATA_SOURCE_DEFINITIONS) {
                var rule = new MigrationMatcher(MigrationTable.of(server)).annotation(annotation);
                if (rule.isEmpty()) {
                    wrong.add(server + ": no row for " + annotation);
                } else if (rule.get().status() == MigrationStatus.NONE_YET
                        || !rule.get().vidocq().contains("`" + POOL + "`")) {
                    wrong.add(server + ": " + annotation + " -> " + rule.get().status() + " " + rule.get().vidocq());
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    private static MigrationRule rule(String server, String annotation) {
        return new MigrationMatcher(MigrationTable.of(server)).annotation(annotation)
                .orElseThrow(() -> new AssertionError(server + ": no row for " + annotation));
    }
}
