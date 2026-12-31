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

import io.vidocq.jakartaee.mansart.data.processor.MansartProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.processing.Completion;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.Processor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Eclipse's compiler (JDT APT) can hand the processor an entity or a repository it already handed it in an earlier
 * round of the same build. The processor wrote each generated file the first time; writing it again made the Filer
 * refuse it ("Source file already created"), one error per entity and per repository (BUG-20261222-20).
 */
class ProcessorHandedTwiceTest {

    @TempDir
    Path out;

    /** Drives {@link MansartProcessor} as JDT can: in the second round, the first round's elements are handed again. */
    static final class HandsTheFirstRoundAgain implements Processor {
        private final Processor mansart = new MansartProcessor();
        private final Map<String, Set<Element>> firstRound = new LinkedHashMap<>();
        private final Set<TypeElement> firstAnnotations = new LinkedHashSet<>();
        private int round;

        @Override
        public Set<String> getSupportedOptions() {
            return mansart.getSupportedOptions();
        }

        @Override
        public Set<String> getSupportedAnnotationTypes() {
            return mansart.getSupportedAnnotationTypes();
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return mansart.getSupportedSourceVersion();
        }

        @Override
        public void init(ProcessingEnvironment env) {
            mansart.init(env);
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment env) {
            round++;
            if (round == 1) {
                firstAnnotations.addAll(annotations);
                for (TypeElement annotation : annotations) {
                    firstRound.put(annotation.getQualifiedName().toString(),
                            new LinkedHashSet<>(env.getElementsAnnotatedWith(annotation)));
                }
            }
            boolean claimed = mansart.process(annotations, env);
            if (round == 2 && !env.processingOver()) {
                mansart.process(firstAnnotations, new Replay(env, firstRound));
            }
            return claimed;
        }

        @Override
        public Iterable<? extends Completion> getCompletions(Element element, AnnotationMirror annotation,
                                                             ExecutableElement member, String userText) {
            return mansart.getCompletions(element, annotation, member, userText);
        }
    }

    /** A round that reports the first round's annotated elements again. */
    private record Replay(RoundEnvironment env, Map<String, Set<Element>> elements) implements RoundEnvironment {
        @Override
        public boolean processingOver() {
            return false;
        }

        @Override
        public boolean errorRaised() {
            return env.errorRaised();
        }

        @Override
        public Set<? extends Element> getRootElements() {
            return env.getRootElements();
        }

        @Override
        public Set<? extends Element> getElementsAnnotatedWith(TypeElement annotation) {
            return elements.getOrDefault(annotation.getQualifiedName().toString(), Set.of());
        }

        @Override
        public Set<? extends Element> getElementsAnnotatedWith(Class<? extends Annotation> annotation) {
            return elements.getOrDefault(annotation.getName(), Set.of());
        }
    }

    @Test
    void anEntityAndARepositoryHandedTwiceAreWrittenOnceWithoutAnError() throws IOException {
        var result = InProcessCompilation.compileSourcesUsing(out, new HandsTheFirstRoundAgain(),
                "demo.Book", """
                        package demo;

                        import jakarta.persistence.Entity;
                        import jakarta.persistence.Id;

                        @Entity
                        public class Book {
                            @Id
                            public Long id;
                            public String title;
                        }
                        """,
                "demo.Books", """
                        package demo;

                        import jakarta.data.repository.BasicRepository;
                        import jakarta.data.repository.Repository;

                        @Repository
                        public interface Books extends BasicRepository<Book, Long> {
                        }
                        """);

        assertThat(result.errors()).isEmpty();
        assertThat(result.success()).isTrue();
        assertThat(result.generated().resolve("demo/_Book.java")).exists();
        assertThat(result.generated().resolve("demo/BooksImpl.java")).exists();
        assertThat(result.generated().resolve("demo/_MansartComponents.java")).exists();
        assertThat(result.generated().resolve("demo/_MansartComponents2.java"))
                .as("nothing new to declare in the second round").doesNotExist();
        Path services = result.classes().resolve("META-INF/services/io.vidocq.jakartaee.mansart.data.core.GeneratedComponents");
        assertThat(Files.readAllLines(services, StandardCharsets.UTF_8)).containsExactly("demo._MansartComponents");
    }
}
