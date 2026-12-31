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
package io.vidocq.runtime.extensions.essentials.devconsole;

import io.vidocq.runtime.config.keys.KeyCatalog;
import io.vidocq.runtime.config.keys.KeyDescriptions;
import io.vidocq.jakartaee.vauban.core.bean.model.InjectionPointInfo;
import io.vidocq.jakartaee.vauban.core.bean.model.QualifierInstance;
import io.vidocq.jakartaee.vauban.indexer.model.AnnotationValue;
import io.vidocq.jakartaee.vauban.indexer.model.DotName;
import io.vidocq.jakartaee.vauban.indexer.model.TypeInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the {@code config} panel knows of the type of a key: the key descriptions the jars ship for {@code vidocq.*},
 * and the {@code @ConfigProperty} injection points of the application; and what it refuses before a reload.
 */
class ConfigTypesTest {

    private static final String CONFIG_PROPERTY = "org.eclipse.microprofile.config.inject.ConfigProperty";

    @TempDir
    Path dir;

    /** A jar's {@code config-user-keys.properties}, as the core and the extensions write them. */
    private static KeyCatalog.Jar written(String text) {
        return new KeyCatalog.Jar(KeyDescriptions.read("test", text), KeyDescriptions.none());
    }

    private static final KeyCatalog.Jar CORE = written("""
            format=1
            vidocq.http.port|type=int
            vidocq.http.port|default=8080
            vidocq.devconsole.enabled|type=boolean
            vidocq.shutdown.grace|type=duration
            vidocq.log.level|values=SEVERE,WARNING,INFO
            vidocq.ratio|type=double
            vidocq.big|type=long
            vidocq.tags|type=list:int
            vidocq.persistence.<name>.url|type=java.net.URI
            """);

    private static ConfigTypes types() {
        return ConfigTypes.of(List.of(CORE), Map.of("greeting.count", "int", "greeting.message", "string"));
    }

    @Test
    void aVidocqKeyHasTheTypeOfItsDescription() {
        ConfigTypes types = types();

        assertEquals("int", types.type("vidocq.http.port"));
        assertEquals("boolean", types.type("vidocq.devconsole.enabled"));
        assertEquals("java.net.URI", types.type("vidocq.persistence.orders.url"), "a pattern names the unit");
        assertEquals("string (SEVERE, WARNING, INFO)", types.type("vidocq.log.level"));
        assertEquals("int", types.type("%dev.vidocq.http.port"), "a profile's key is read as the key");
    }

    @Test
    void anApplicationKeyHasTheTypeOfItsInjectionPoints() {
        ConfigTypes types = types();

        assertEquals("int", types.type("greeting.count"));
        assertEquals("string", types.type("greeting.message"));
        assertEquals("", types.type("nobody.reads.this"), "unknown: no type");
    }

    @Test
    void whatAJarWritesWinsOverAnInjectionPoint() {
        ConfigTypes types = ConfigTypes.of(List.of(CORE), Map.of("vidocq.http.port", "java.lang.String"));

        assertEquals("int", types.type("vidocq.http.port"));
    }

    @Test
    void aValueThatIsNotOfItsTypeIsRefused() {
        ConfigTypes types = types();

        assertEquals(Optional.of("is not an int"), types.refusal("greeting.count", "abc"));
        assertEquals(Optional.of("is not an int"), types.refusal("vidocq.http.port", "80.5"));
        assertEquals(Optional.of("is not a long"), types.refusal("vidocq.big", "x"));
        assertEquals(Optional.of("is not a double"), types.refusal("vidocq.ratio", "half"));
        assertEquals(Optional.of("is not a duration, written like PT30S"),
                types.refusal("vidocq.shutdown.grace", "30 seconds"));
        assertEquals(Optional.of("is not one of SEVERE, WARNING, INFO"), types.refusal("vidocq.log.level", "LOUD"));
        assertEquals(Optional.of("'x' is not an int"), types.refusal("vidocq.tags", "1,x"));
        assertEquals("is not a boolean (true, yes, y, on, 1, false, no, n, off, 0)",
                types.refusal("vidocq.devconsole.enabled", "maybe").orElseThrow());
    }

    @Test
    void aValueOfItsTypeAnExpressionOrAnUnknownKeyIsAccepted() {
        ConfigTypes types = types();

        assertEquals(Optional.empty(), types.refusal("greeting.count", "42"));
        assertEquals(Optional.empty(), types.refusal("vidocq.http.port", "${PORT}"), "the runtime expands it");
        assertEquals(Optional.empty(), types.refusal("vidocq.devconsole.enabled", "TRUE"));
        assertEquals(Optional.empty(), types.refusal("vidocq.shutdown.grace", "PT30S"));
        assertEquals(Optional.empty(), types.refusal("vidocq.log.level", "info"), "regardless of case");
        assertEquals(Optional.empty(), types.refusal("greeting.message", "anything"));
        assertEquals(Optional.empty(), types.refusal("nobody.reads.this", "anything"));
    }

    /**
     * What the runtime cannot convert, though the key descriptions let it by: an empty value, which MicroProfile
     * Config reads as no value and the native converters fail on, and white space around a value, which neither the
     * native converters nor Ravel's trim. A key of type {@code string} without allowed values takes both as text, and
     * a key of no known type takes anything.
     */
    @Test
    void anEmptyOrPaddedValueOfATypedKeyIsRefused() {
        ConfigTypes types = types();

        assertEquals(Optional.of("is empty: the key takes a value of type int"), types.refusal("vidocq.http.port", ""));
        assertEquals(Optional.of("is empty: the key takes a value of type int"), types.refusal("greeting.count", ""));
        String padded = "has white space around it: the key takes a value of type ";
        assertEquals(Optional.of(padded + "int without it"), types.refusal("vidocq.http.port", " 8080"));
        assertEquals(Optional.of(padded + "int without it"), types.refusal("vidocq.http.port", "8080\n"));
        assertEquals(Optional.of(padded + "duration without it"), types.refusal("vidocq.shutdown.grace", " PT5S"));
        assertEquals(Optional.of(padded + "boolean without it"), types.refusal("vidocq.devconsole.enabled", "true "));
        assertEquals(Optional.of(padded + "string (SEVERE, WARNING, INFO) without it"),
                types.refusal("vidocq.log.level", " INFO"));
        assertEquals(Optional.of(padded + "list:int without it"), types.refusal("vidocq.tags", " 1,2"));
        assertEquals(Optional.of(padded + "java.net.URI without it"),
                types.refusal("vidocq.persistence.orders.url", "jdbc:h2:mem:x "));

        assertEquals(Optional.empty(), types.refusal("greeting.message", ""), "a string may be empty");
        assertEquals(Optional.empty(), types.refusal("greeting.message", " Hello "), "and padded");
        assertEquals(Optional.empty(), types.refusal("nobody.reads.this", ""), "a key of no type takes anything");
        assertEquals(Optional.empty(), types.refusal("nobody.reads.this", " x "));
    }

    /** A secret's refusal quotes no part of its value: a list names its offending item otherwise. */
    @Test
    void aSecretsRefusalQuotesNoItemOfIt() {
        ConfigTypes types = ConfigTypes.of(List.of(CORE), Map.of("app.pins", "list:int"));

        assertEquals(Optional.of("'s3cr3t' is not an int"), types.refusal("app.pins", "1,s3cr3t", false));
        assertEquals(Optional.of("is not of type list:int"), types.refusal("app.pins", "1,s3cr3t", true));
        assertEquals(Optional.of("is not an int"), types.refusal("vidocq.http.port", "s3cr3t", true));
        assertEquals(Optional.of("is empty: the key takes a value of type list:int"),
                types.refusal("app.pins", "", true));
    }

    @Test
    void theShapeTellsThePageWhichFieldFitsTheType() {
        ConfigTypes types = types();

        assertEquals("{\"type\":\"boolean\"}", types.shape("vidocq.devconsole.enabled"));
        assertEquals("{\"type\":\"integer\"}", types.shape("vidocq.http.port"));
        assertEquals("{\"type\":\"integer\"}", types.shape("vidocq.big"));
        assertEquals("{\"type\":\"number\"}", types.shape("vidocq.ratio"));
        assertEquals("{\"enum\":[\"SEVERE\",\"WARNING\",\"INFO\"]}", types.shape("vidocq.log.level"));
        assertEquals("{\"type\":\"string\",\"description\":\"" + ConfigTypes.DURATION_HINT + "\"}",
                types.shape("vidocq.shutdown.grace"));
        assertEquals("", types.shape("greeting.message"), "a text field, as without a shape");
        assertEquals("", types.shape("vidocq.tags"));
        assertEquals("", types.shape("nobody.reads.this"));
    }

    @Test
    void theInjectionPointsGiveTheKeyAndTheTypeTheValueConvertsTo() {
        List<InjectionPointInfo> points = List.of(
                point("greeting.message", new TypeInfo.ClassType(DotName.of("java.lang.String"))),
                point("greeting.count", new TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind.INT)),
                point("greeting.loud", new TypeInfo.ClassType(DotName.of("java.lang.Boolean"))),
                point("greeting.ratio", new TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind.FLOAT)),
                point("greeting.max", new TypeInfo.ClassType(DotName.of("java.lang.Long"))),
                point("greeting.delay", new TypeInfo.ClassType(DotName.of("java.time.Duration"))),
                point("greeting.optional", optionalOf(new TypeInfo.ClassType(DotName.of("java.lang.Integer")))),
                point("greeting.names", new TypeInfo.ParameterizedType(DotName.of("java.util.List"),
                        List.of(new TypeInfo.ClassType(DotName.of("java.lang.String"))), null)),
                point("greeting.sizes", new TypeInfo.ArrayType(
                        new TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind.INT), 1)),
                point("greeting.site", new TypeInfo.ClassType(DotName.of("java.net.URI"))),
                point("greeting.letter", new TypeInfo.PrimitiveType(TypeInfo.PrimitiveType.Kind.CHAR)),
                point("", new TypeInfo.ClassType(DotName.of("java.lang.String"))),
                new InjectionPointInfo(new TypeInfo.ClassType(DotName.of("java.lang.String")),
                        Set.of(QualifierInstance.DEFAULT), InjectionPointInfo.InjectionKind.FIELD, "field A.b"));

        assertEquals(Map.of("greeting.message", "string", "greeting.count", "int", "greeting.loud", "boolean",
                        "greeting.ratio", "double", "greeting.max", "long", "greeting.delay", "duration",
                        "greeting.optional", "int", "greeting.names", "list:string", "greeting.sizes", "list:int",
                        "greeting.site", "java.net.URI"),
                ConfigTypes.injected(points));
    }

    @Test
    void anInjectedKeyThatNoDescriptionCanHoldIsLeftOut() {
        ConfigTypes types = ConfigTypes.of(List.of(), Map.of("a.\"quoted\".key", "int", "b.key", "int"));

        assertEquals("", types.type("a.\"quoted\".key"));
        assertEquals("int", types.type("b.key"));
    }

    @Test
    void theDescriptionsAreReadFromEveryJarTheLoaderSees() throws IOException {
        Path classes = dir.resolve("classes");
        Files.createDirectories(classes.resolve("META-INF/vidocq"));
        Files.writeString(classes.resolve(KeyCatalog.WRITTEN), "format=1\nvidocq.http.port|type=int\n");
        Files.writeString(classes.resolve(KeyCatalog.GENERATED), "format=1\nshop.size|type=long\n");

        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, null)) {
            ConfigTypes types = ConfigTypes.read(loader, Map.of("greeting.count", "int"));

            assertEquals("int", types.type("vidocq.http.port"));
            assertEquals("long", types.type("shop.size"));
            assertEquals("int", types.type("greeting.count"));
        }
    }

    @Test
    void withoutALoaderOnlyTheInjectionPointsAreKnown() {
        ConfigTypes types = ConfigTypes.read(null, Map.of("greeting.count", "int"));

        assertEquals("int", types.type("greeting.count"));
        assertEquals("", ConfigTypes.NONE.type("greeting.count"));
        assertEquals(Map.of(), ConfigTypes.injected((io.vidocq.jakartaee.vauban.core.container.VaubanContainer) null));
    }

    private static InjectionPointInfo point(String name, TypeInfo type) {
        QualifierInstance qualifier = new QualifierInstance(DotName.of(CONFIG_PROPERTY),
                Map.of("name", new AnnotationValue.StringVal(name)));
        return new InjectionPointInfo(type, Set.of(qualifier), InjectionPointInfo.InjectionKind.FIELD,
                "field Greeting." + name);
    }

    /** Reading the types costs the panel its types only: a failure gives no type, never a panel without its keys. */
    @Test
    void aFailedReadingGivesNoType() {
        assertEquals("", ConfigTypes.orNone(() -> {
            throw new IllegalStateException("a value that must not be logged");
        }).type("vidocq.pool.maxSize"));
        assertEquals("", ConfigTypes.orNone(() -> {
            throw new NoClassDefFoundError("io/vidocq/runtime/config/keys/KeyCatalog");
        }).type("vidocq.pool.maxSize"));
        ConfigTypes read = ConfigTypes.of(List.of(), Map.of("greeting.count", "int"));
        assertEquals("int", ConfigTypes.orNone(() -> read).type("greeting.count"));
    }

    private static TypeInfo optionalOf(TypeInfo type) {
        return new TypeInfo.ParameterizedType(DotName.of("java.util.Optional"), List.of(type), null);
    }
}
