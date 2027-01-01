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
package io.vidocq.microprofile.grimm.internal.scanner;

import io.vidocq.microprofile.grimm.internal.config.ScanConfig;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.eclipse.microprofile.openapi.models.OpenAPI;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tags of an operation marked hidden are not listed in the document, unless a published operation also has them. */
class HiddenOperationTagsTest {

    @Path("/visible")
    static class Visible {
        @GET
        @Tag(name = "public", description = "published")
        public String get() {
            return "v";
        }

        @GET
        @Path("hidden")
        @Operation(hidden = true)
        @Tag(name = "internal-method", description = "only a hidden operation carries it")
        @Tag(name = "public", description = "redeclared by a hidden operation")
        public String hidden() {
            return "h";
        }
    }

    @Tag(name = "internal-class", description = "a class whose operations are all hidden")
    @Path("/internal")
    static class AllHidden {
        @GET
        @Operation(hidden = true)
        public String get() {
            return "i";
        }
    }

    @Tag(name = "plain-class", description = "a class that is not a resource")
    static class NotAResource {
        @Tag(name = "plain-method")
        public String get() {
            return "p";
        }
    }

    private static List<String> tagNames(Class<?>... classes) {
        OpenAPI model = new AnnotationScanner(ScanConfig.defaultConfig()).scanClasses(List.of(classes));
        return model.getTags() == null ? List.of()
                : model.getTags().stream().map(org.eclipse.microprofile.openapi.models.tags.Tag::getName).toList();
    }

    @Test
    void a_tag_only_a_hidden_operation_carries_is_not_listed() {
        assertEquals(List.of("public"), tagNames(Visible.class));
    }

    @Test
    void the_class_tag_of_a_resource_whose_operations_are_all_hidden_is_not_listed() {
        assertEquals(List.of("public"), tagNames(AllHidden.class, Visible.class));
    }

    @Test
    void the_description_of_a_tag_comes_from_a_published_operation() {
        OpenAPI model = new AnnotationScanner(ScanConfig.defaultConfig()).scanClasses(List.of(Visible.class));

        assertEquals("published", model.getTags().getFirst().getDescription());
    }

    @Test
    void a_class_that_is_not_a_resource_keeps_its_tags() {
        assertEquals(List.of("plain-class", "plain-method"), tagNames(NotAResource.class));
    }
}
