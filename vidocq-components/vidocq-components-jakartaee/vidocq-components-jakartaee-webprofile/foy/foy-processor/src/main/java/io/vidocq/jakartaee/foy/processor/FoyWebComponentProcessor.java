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
package io.vidocq.jakartaee.foy.processor;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.Writer;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Generates one {@code X$$FoyComponent} class per annotated web component, plus the
 * {@code META-INF/services/io.vidocq.jakartaee.foy.spi.gen.WebComponent} registration file.
 */
@SupportedAnnotationTypes("*")
public final class FoyWebComponentProcessor extends AbstractProcessor {

    private static final String SERVICE = "io.vidocq.jakartaee.foy.spi.gen.WebComponent";

    private final Set<String> generated = new LinkedHashSet<>();
    /** Binary names already visited: a nested type can be a root as well as a member of its owner. */
    private final Set<String> visited = new HashSet<>();
    private Element anyOrigin;
    private Element firstType;
    private ClassIndexWriter classIndex;

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (roundEnv.processingOver()) {
            finish();
            return false;
        }
        for (Element root : roundEnv.getRootElements()) {
            visit(root);
        }
        return false;
    }

    private void visit(Element element) {
        if (!(element instanceof TypeElement type)) {
            return;
        }
        // Source mode never visits these; class-file mode would, and they cannot get a companion.
        if (type.getNestingKind() == NestingKind.ANONYMOUS || type.getNestingKind() == NestingKind.LOCAL) {
            return;
        }
        if (!visited.add(processingEnv.getElementUtils().getBinaryName(type).toString())) {
            return;
        }
        classIndex().add(type);
        if (firstType == null) {
            firstType = type;
        }
        var model = ComponentModel.from(type, processingEnv);
        if (model.isPresent()) {
            String reason = ComponentModel.notGeneratableReason(type);
            if (reason == null) {
                try {
                    generated.add(ComponentSourceWriter.write(model.get(), processingEnv.getFiler(), type));
                    anyOrigin = type;
                } catch (IOException e) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                            "foy: cannot generate component for " + model.get().typeFqcn() + ": " + e, type);
                }
            } else if (model.get().annotated()) {
                note(type, reason);
            }
        }
        for (Element member : type.getEnclosedElements()) {
            visit(member);
        }
    }

    private void note(TypeElement type, String reason) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                "foy: no generated component for " + type.getQualifiedName() + " (" + reason
                        + "); it will be resolved at runtime", type);
    }

    private ClassIndexWriter classIndex() {
        if (classIndex == null) {
            classIndex = new ClassIndexWriter(processingEnv);
        }
        return classIndex;
    }

    /** Writes {@link DependencyHints#MARKER} when a component or a class-index entry was produced. */
    private void writeMarker() {
        if (generated.isEmpty() && classIndex == null) {
            return;
        }
        String version = FoyWebComponentProcessor.class.getPackage().getImplementationVersion();
        try {
            FileObject f = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                    DependencyHints.MARKER, anyOrigin != null ? anyOrigin : firstType);
            try (Writer w = f.openWriter()) {
                w.write("processor=foy-processor\nversion=" + (version != null ? version : "unknown") + "\n");
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "foy: cannot write the processed marker: " + e);
        }
    }

    /**
     * The lines {@code resource} held in the class output before this compilation, blanks and comments left out. An IDE
     * compiles the changed sources only, over the output of its previous build (BUG-20261222-51): what this
     * compilation writes must keep the entries of the classes it did not see. Under Maven the file is gone first.
     */
    static List<String> previousLines(ProcessingEnvironment env, String resource) {
        try {
            return env.getFiler().getResource(StandardLocation.CLASS_OUTPUT, "", resource).getCharContent(true)
                    .toString().lines().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        } catch (IOException | IllegalArgumentException _) {
            // a first build: nothing written before
            return List.of();
        }
    }

    /**
     * The type of a binary name, or {@code null} when the class is gone: a nested type as {@code Outer.Inner}, a
     * top-level class whose name holds a {@code $} (a generated {@code X$$CassiniAdapter}) as it is.
     */
    static TypeElement typeOf(ProcessingEnvironment env, String binaryName) {
        TypeElement type = env.getElementUtils().getTypeElement(binaryName);
        return type != null ? type : env.getElementUtils().getTypeElement(binaryName.replace('$', '.'));
    }

    private void finish() {
        if (classIndex != null) {
            try {
                classIndex.keepPrevious(visited);
                classIndex.write();
            } catch (IOException e) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "foy: cannot write the class index: " + e);
            }
        }
        writeMarker();
        writeServices();
        if (anyOrigin != null && !processingEnv.getElementUtils().getModuleOf(anyOrigin).isUnnamed()) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                    "foy: add to module-info: provides " + SERVICE + " with " + String.join(", ", generated) + ";");
        }
    }

    /** A companion of a class this compilation did not see stays while the class and the companion are there. */
    private boolean stillGenerated(String companion) {
        String suffix = ClassIndexWriter.COMPANION_SUFFIX;
        String owner = companion.endsWith(suffix) ? companion.substring(0, companion.length() - suffix.length()) : "";
        return !owner.isEmpty() && !visited.contains(owner)
                && typeOf(processingEnv, companion) != null && typeOf(processingEnv, owner) != null;
    }

    private void writeServices() {
        String services = "META-INF/services/" + SERVICE;
        List<String> previous = previousLines(processingEnv, services);
        Set<String> listed = new LinkedHashSet<>(generated);
        previous.stream().filter(this::stillGenerated).forEach(listed::add);
        if (listed.isEmpty() && previous.isEmpty()) {
            return;
        }
        try {
            Element[] origins = anyOrigin != null ? new Element[] {anyOrigin} : new Element[0];
            FileObject f = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", services, origins);
            try (Writer w = f.openWriter()) {
                for (String g : listed) {
                    w.write(g + "\n");
                }
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "foy: cannot write the services file: " + e);
        }
    }
}
