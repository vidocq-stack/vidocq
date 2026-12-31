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
package io.vidocq.jakartaee.kerckhoffs.cdi;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.build.compatible.spi.BuildCompatibleExtension;
import jakarta.enterprise.inject.build.compatible.spi.Enhancement;
import jakarta.enterprise.inject.build.compatible.spi.Synthesis;
import jakarta.enterprise.event.Startup;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticBeanBuilder;
import jakarta.enterprise.inject.build.compatible.spi.SyntheticComponents;
import jakarta.enterprise.lang.model.AnnotationInfo;
import jakarta.enterprise.lang.model.AnnotationMember;
import jakarta.enterprise.lang.model.declarations.ClassInfo;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Singleton;
import jakarta.security.enterprise.authentication.mechanism.http.BasicAuthenticationMechanismDefinition;
import jakarta.security.enterprise.authentication.mechanism.http.CustomFormAuthenticationMechanismDefinition;
import jakarta.security.enterprise.authentication.mechanism.http.FormAuthenticationMechanismDefinition;
import jakarta.security.enterprise.authentication.mechanism.http.HttpAuthenticationMechanism;
import jakarta.security.enterprise.authentication.mechanism.http.OpenIdAuthenticationMechanismDefinition;
import jakarta.security.enterprise.authentication.mechanism.http.RememberMe;
import jakarta.security.enterprise.identitystore.DatabaseIdentityStoreDefinition;
import jakarta.security.enterprise.identitystore.IdentityStore;
import jakarta.security.enterprise.identitystore.IdentityStoreHandler;
import jakarta.security.enterprise.identitystore.InMemoryIdentityStoreDefinition;
import jakarta.security.enterprise.identitystore.LdapIdentityStoreDefinition;
import jakarta.security.enterprise.identitystore.Pbkdf2PasswordHash;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Makes the identity stores of an application reach the {@link IdentityStoreHandler} (Jakarta
 * Security 4.0, sections 3.2.4 and 3.4.3): one {@link IdentityStore} bean per
 * {@link InMemoryIdentityStoreDefinition}, and the default handler over every store bean. It registers the mechanisms
 * of the BASIC, FORM and custom FORM definitions, and the built-in {@link Pbkdf2PasswordHash}. A definition of the
 * specification it has no implementation for fails the deployment, and so the build that freezes it.
 *
 * <p>It works at build, from the classes of the deployment only; what it found travels in the
 * parameters of the synthetic beans.
 */
public class KerckhoffsExtension implements BuildCompatibleExtension {

    /** The parameter that tells two synthetic beans of equal signature apart. */
    private static final String ORIGIN = "origin";

    /** A definition and the class that declares it. */
    record Declared(String origin, AnnotationInfo definition) {
    }

    private final List<Declared> inMemoryDefinitions = new ArrayList<>();
    private final List<Declared> basicDefinitions = new ArrayList<>();
    private final List<Declared> formDefinitions = new ArrayList<>();
    private final List<Declared> customFormDefinitions = new ArrayList<>();
    /** The mechanism and identity store definitions without an implementation, {@code @Name on class}. */
    private final SortedSet<String> unsupportedMechanisms = new TreeSet<>();
    private final SortedSet<String> unsupportedStores = new TreeSet<>();
    /** The mechanism classes with {@code @RememberMe}, for {@link MechanismStartCheck}. */
    private final SortedSet<String> rememberMeMechanisms = new TreeSet<>();
    private boolean applicationHandler;

    /** A handler the application provides replaces the default one (section 3.4.3): there is only ever one. */
    @Enhancement(types = IdentityStoreHandler.class, withSubtypes = true)
    public void collectApplicationHandler(ClassInfo candidate) {
        if (!candidate.isInterface() && !candidate.isAbstract()) applicationHandler = true;
    }

    @Enhancement(types = Object.class, withSubtypes = true, withAnnotations = InMemoryIdentityStoreDefinition.class)
    public void collectInMemoryDefinition(ClassInfo declaring) {
        inMemoryDefinitions.add(new Declared(declaring.name(), declaring.annotation(InMemoryIdentityStoreDefinition.class)));
    }

    /** The definition is repeatable (section 3.8.1): one annotation, or several held by the container annotation. */
    @Enhancement(types = Object.class, withSubtypes = true, withAnnotations = {
            BasicAuthenticationMechanismDefinition.class, BasicAuthenticationMechanismDefinition.List.class})
    public void collectBasicDefinition(ClassInfo declaring) {
        for (AnnotationInfo annotation : declaring.annotations()) {
            String name = annotation.name().replace('$', '.');
            if (name.equals(BasicAuthenticationMechanismDefinition.class.getCanonicalName())) {
                basicDefinitions.add(new Declared(declaring.name(), annotation));
            } else if (name.equals(BasicAuthenticationMechanismDefinition.List.class.getCanonicalName())) {
                for (AnnotationMember repeated : annotation.member("value").asArray()) {
                    basicDefinitions.add(new Declared(declaring.name(), repeated.asNestedAnnotation()));
                }
            }
        }
    }

    @Enhancement(types = Object.class, withSubtypes = true, withAnnotations = FormAuthenticationMechanismDefinition.class)
    public void collectFormDefinition(ClassInfo declaring) {
        formDefinitions.add(new Declared(declaring.name(), declaring.annotation(FormAuthenticationMechanismDefinition.class)));
    }

    /** A custom FORM definition: the login to continue of FORM, with the application's own login page (3.8.1). */
    @Enhancement(types = Object.class, withSubtypes = true,
            withAnnotations = CustomFormAuthenticationMechanismDefinition.class)
    public void collectCustomFormDefinition(ClassInfo declaring) {
        customFormDefinitions.add(new Declared(declaring.name(),
                declaring.annotation(CustomFormAuthenticationMechanismDefinition.class)));
    }

    /** OpenID Connect (section 2.4.4) is milestone K5 of PLAN.md; the definition is repeatable. */
    @Enhancement(types = Object.class, withSubtypes = true, withAnnotations = {
            OpenIdAuthenticationMechanismDefinition.class, OpenIdAuthenticationMechanismDefinition.List.class})
    public void collectOpenIdDefinition(ClassInfo declaring) {
        unsupportedMechanisms.add(on(OpenIdAuthenticationMechanismDefinition.class, declaring));
    }

    /** The database and LDAP identity stores (sections 3.4.1 and 3.4.2) are milestone K4 of PLAN.md. */
    @Enhancement(types = Object.class, withSubtypes = true, withAnnotations = {
            DatabaseIdentityStoreDefinition.class, LdapIdentityStoreDefinition.class})
    public void collectExternalStoreDefinition(ClassInfo declaring) {
        if (declaring.hasAnnotation(DatabaseIdentityStoreDefinition.class)) {
            unsupportedStores.add(on(DatabaseIdentityStoreDefinition.class, declaring));
        }
        if (declaring.hasAnnotation(LdapIdentityStoreDefinition.class)) {
            unsupportedStores.add(on(LdapIdentityStoreDefinition.class, declaring));
        }
    }

    /** {@code @RememberMe} is inherited: a mechanism has the one of its superclass. */
    @Enhancement(types = HttpAuthenticationMechanism.class, withSubtypes = true)
    public void collectRememberMe(ClassInfo mechanism) {
        for (ClassInfo type = mechanism; type != null; type = type.superClassDeclaration()) {
            if (type.hasAnnotation(RememberMe.class)) rememberMeMechanisms.add(mechanism.name());
        }
    }

    private static String on(Class<? extends Annotation> definition, ClassInfo declaring) {
        return on(definition, declaring.name());
    }

    private static String on(Class<? extends Annotation> definition, String declaring) {
        return "@" + definition.getSimpleName() + " on " + declaring;
    }

    /**
     * Fails the deployment of an application that asks for a mechanism or an identity store Kerckhoffs does not have:
     * without it, every caller would be refused, and nothing would say why (BUG-20261205-03).
     */
    private void refuseUnsupportedDefinitions() {
        List<String> problems = new ArrayList<>();
        if (!unsupportedMechanisms.isEmpty()) {
            problems.add(String.join(", ", unsupportedMechanisms) + ": use the BASIC, FORM or custom FORM definition, or"
                    + " write a bean that implements HttpAuthenticationMechanism");
        }
        if (!unsupportedStores.isEmpty()) {
            problems.add(String.join(", ", unsupportedStores) + ": write a bean that implements IdentityStore and looks"
                    + " the caller up there");
        }
        if (!problems.isEmpty()) {
            throw new DeploymentException("Kerckhoffs does not implement these definitions yet, remove them. "
                    + String.join("; ", problems));
        }
    }

    @Synthesis
    public void synthesizeBeans(SyntheticComponents components) {
        refuseUnsupportedDefinitions();
        // The built-in password hash, for every application: a new one per injection, which initialize(Map) configures.
        components.addBean(Pbkdf2PasswordHash.class)
                .type(Pbkdf2PasswordHash.class)
                .scope(Dependent.class)
                .createWith(Pbkdf2PasswordHashCreator.class);
        for (Declared declared : inMemoryDefinitions) {
            components.addBean(IdentityStore.class)
                    .type(IdentityStore.class)
                    .scope(Singleton.class)
                    // The origin tells two definitions apart: the container merges beans of equal parameters.
                    .withParam(ORIGIN, declared.origin())
                    .withParam("definition", declared.definition())
                    .createWith(InMemoryIdentityStoreCreator.class);
        }
        for (Declared declared : basicDefinitions) {
            var builder = components.addBean(HttpAuthenticationMechanism.class)
                    .type(HttpAuthenticationMechanism.class)
                    .scope(Singleton.class)
                    .withParam(ORIGIN, declared.origin())
                    .withParam("realmName", literal(declared, text(declared.definition(), "realmName", "")));
            qualify(builder, declared, BasicAuthenticationMechanismDefinition.BasicAuthenticationMechanism.class);
            builder.createWith(BasicMechanismCreator.class);
        }
        for (Declared declared : formDefinitions) addFormMechanism(components, declared, false);
        for (Declared declared : customFormDefinitions) addFormMechanism(components, declared, true);
        if (!applicationHandler) {
            components.addBean(IdentityStoreHandler.class)
                    .type(IdentityStoreHandler.class)
                    .scope(Singleton.class)
                    .createWith(IdentityStoreHandlerCreator.class);
        }
        // Which beans are enabled is known at start only, whether this extension ran then or at build.
        components.addObserver(Startup.class)
                .priority(MechanismStartCheck.PRIORITY)
                .withParam(MechanismStartCheck.DEFINITIONS, mechanismDefinitions())
                .withParam(MechanismStartCheck.REMEMBER_ME, rememberMeMechanisms.toArray(String[]::new))
                .observeWith(MechanismStartCheck.class);
    }

    /** The definitions a mechanism is registered for, {@code @Name on class}. */
    private String[] mechanismDefinitions() {
        List<String> definitions = new ArrayList<>();
        for (Declared basic : basicDefinitions) {
            definitions.add(on(BasicAuthenticationMechanismDefinition.class, basic.origin()));
        }
        for (Declared form : formDefinitions) {
            definitions.add(on(FormAuthenticationMechanismDefinition.class, form.origin()));
        }
        for (Declared customForm : customFormDefinitions) {
            definitions.add(on(CustomFormAuthenticationMechanismDefinition.class, customForm.origin()));
        }
        return definitions.toArray(String[]::new);
    }

    /** The FORM mechanism of a definition, or the custom FORM one: both read their {@code @LoginToContinue}. */
    private static void addFormMechanism(SyntheticComponents components, Declared declared, boolean custom) {
        AnnotationInfo login = declared.definition().hasMember("loginToContinue")
                ? declared.definition().member("loginToContinue").asNestedAnnotation() : null;
        if (!text(login, "useForwardToLoginExpression", "").isEmpty()) {
            throw new DeploymentException("useForwardToLoginExpression of " + declared.origin()
                    + " is an expression: only useForwardToLogin is supported yet");
        }
        components.addBean(HttpAuthenticationMechanism.class)
                .type(HttpAuthenticationMechanism.class)
                .scope(Singleton.class)
                .withParam(ORIGIN, declared.origin())
                .withParam("custom", custom)
                .withParam("loginPage", literal(declared, text(login, "loginPage", "/login")))
                .withParam("errorPage", literal(declared, text(login, "errorPage", "/login-error")))
                .withParam("forwardToLogin",
                        login == null || !login.hasMember("useForwardToLogin") || login.member("useForwardToLogin").asBoolean())
                .createWith(FormMechanismCreator.class);
    }

    /**
     * An attribute of a mechanism definition, as a literal: written as text or as an Expression Language string
     * literal ({@code ${'name'}}); a richer expression waits for Jakarta Expression Language (PLAN.md, K3).
     */
    private static String literal(Declared declared, String value) {
        if (!value.startsWith("${")) return value;
        if (value.endsWith("}") && value.length() >= 5) {
            String inner = value.substring(2, value.length() - 1).trim();
            char quote = inner.charAt(0);
            if ((quote == '\'' || quote == '"') && inner.length() >= 2 && inner.charAt(inner.length() - 1) == quote
                    && inner.indexOf(quote, 1) == inner.length() - 1) {
                return inner.substring(1, inner.length() - 1);
            }
        }
        throw new DeploymentException("An attribute of the mechanism declared by " + declared.origin()
                + " is an expression (" + value + "): only a literal is supported yet");
    }

    /**
     * Gives the mechanism the qualifiers its definition names (section 3.8.1). A definition that names none, or only
     * {@code fallback}, the default the annotation declares, keeps {@code fallback}, and stays the {@code @Default}
     * mechanism of the application as well: whether the language model shows the default member or not
     * (KERCK-20261118-01).
     */
    private static void qualify(SyntheticBeanBuilder<?> builder, Declared declared,
                                Class<? extends Annotation> fallback) {
        List<AnnotationMember> named = declared.definition().hasMember("qualifiers")
                ? declared.definition().member("qualifiers").asArray() : List.of();
        if (named.isEmpty() || isOnly(named, fallback)) {
            builder.qualifier(fallback);
            builder.qualifier(Default.class);
            return;
        }
        // By its declaration, never by loading the class here: the container resolves the annotation itself.
        for (AnnotationMember qualifier : named) {
            builder.qualifier(new QualifierUsage(qualifier.asType().asClass().declaration()));
        }
    }

    /** Whether {@code named} holds {@code qualifier} and nothing else. */
    private static boolean isOnly(List<AnnotationMember> named, Class<? extends Annotation> qualifier) {
        return named.size() == 1 && named.getFirst().asType().asClass().declaration().name()
                .equals(qualifier.getName());
    }

    /** A qualifier annotation without members, described by its declaration. */
    private record QualifierUsage(ClassInfo declaration) implements AnnotationInfo {

        @Override
        public boolean hasMember(String name) {
            return false;
        }

        @Override
        public AnnotationMember member(String name) {
            return null;
        }

        @Override
        public Map<String, AnnotationMember> members() {
            return Map.of();
        }
    }

    /** A text attribute of {@code annotation}, or {@code fallback} when the annotation or the attribute is absent. */
    private static String text(AnnotationInfo annotation, String name, String fallback) {
        return annotation != null && annotation.hasMember(name) ? annotation.member(name).asString() : fallback;
    }
}
