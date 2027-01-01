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
package io.vidocq.jakartaee.vauban.processor.codegen.provider;

import io.vidocq.jakartaee.vauban.indexer.model.AnnotationInfo;
import io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue;
import io.vidocq.jakartaee.vauban.indexer.model.ClassInfo;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.MethodInfo;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member name, or an enum constant name, of an annotation type of a dependency is written into the generated provider
 * as an identifier and inside string literals: a name that is no Java identifier leaves the whole type out, which the
 * container then reads when it runs, rather than putting it in the source.
 */
class AnnotationMemberNamesTest {

    private static final DotName STRING = DotName.of("java.lang.String");
    private static final DotName COLOR = DotName.of("dep.Color");
    private static final int PUBLIC_ABSTRACT = 0x0401;

    private static AnnotationInfo runtime() {
        return new AnnotationInfo(DotName.of("java.lang.annotation.Retention"), Map.of("value",
                new AnnotationValue.EnumVal(DotName.of("java.lang.annotation.RetentionPolicy"), "RUNTIME")));
    }

    private static MethodInfo member(String name, TypeInfo type, AnnotationValue defaultValue) {
        return new MethodInfo(name, type, List.of(), List.of(), PUBLIC_ABSTRACT, List.of(), defaultValue);
    }

    private static ClassInfo annotation(MethodInfo... members) {
        return new ClassInfo(DotName.of("dep.Marker"), DotName.of("java.lang.Object"),
                List.of(DotName.of("java.lang.annotation.Annotation")), 0x2601, List.of(), List.of(members),
                List.of(runtime()), ClassInfo.ClassKind.ANNOTATION, "Marker");
    }

    @Test
    void a_type_whose_names_are_identifiers_is_rendered() {
        var rendered = AnnotationArtefacts.render(List.of(annotation(
                member("value", new TypeInfo.ClassType(STRING), new AnnotationValue.StringVal("x")),
                member("color", new TypeInfo.ClassType(COLOR), new AnnotationValue.EnumVal(COLOR, "RED")))));

        assertFalse(rendered.isEmpty());
        assertTrue(rendered.literals().contains("dep.Color.RED"), rendered.literals());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad\"name", "x y", "a;b", "class", "1st", "", "a\nb", "m() { evil(); } int z"})
    void a_member_name_that_is_no_identifier_leaves_the_type_out(String name) {
        var rendered = AnnotationArtefacts.render(List.of(annotation(
                member(name, new TypeInfo.ClassType(STRING), null))));

        assertTrue(rendered.isEmpty(), rendered.methods());
        assertTrue(rendered.literals().isEmpty(), rendered.literals());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RED; evil()", "a-b", "enum", "A B"})
    void an_enum_constant_name_that_is_no_identifier_leaves_the_type_out(String constant) {
        var rendered = AnnotationArtefacts.render(List.of(annotation(
                member("color", new TypeInfo.ClassType(COLOR), new AnnotationValue.EnumVal(COLOR, constant)))));

        assertTrue(rendered.isEmpty(), rendered.methods());
    }

    @Test
    void a_member_name_of_a_nested_default_that_is_no_identifier_leaves_the_type_out() {
        var inner = new ClassInfo(DotName.of("dep.Inner"), DotName.of("java.lang.Object"),
                List.of(DotName.of("java.lang.annotation.Annotation")), 0x2601, List.of(),
                List.of(member("value", new TypeInfo.ClassType(STRING), new AnnotationValue.StringVal("i"))),
                List.of(runtime()), ClassInfo.ClassKind.ANNOTATION, "Inner");
        var nested = new AnnotationValue.AnnotationVal(new AnnotationInfo(DotName.of("dep.Inner"),
                Map.of("a\" + evil() + \"", new AnnotationValue.StringVal("x"))));

        var rendered = AnnotationArtefacts.render(List.of(inner, annotation(
                member("inner", new TypeInfo.ClassType(DotName.of("dep.Inner")), nested))));

        assertFalse(rendered.methods().contains("Marker"), rendered.methods());
        assertFalse(rendered.literals().contains("evil()"), rendered.literals());
    }
}
