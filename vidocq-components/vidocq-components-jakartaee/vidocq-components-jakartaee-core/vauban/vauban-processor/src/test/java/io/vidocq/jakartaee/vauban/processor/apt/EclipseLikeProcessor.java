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
package io.vidocq.jakartaee.vauban.processor.apt;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.FileSystemNotFoundException;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import javax.tools.JavaFileObject;

/**
 * Runs {@code delegate} with an {@link Elements} that answers {@link Elements#getFileObjectOf} for a binary type as
 * Eclipse's compiler does (JDT APT: Eclipse, VS Code's Java extension; read in {@code ElementsImpl9} of JDT 3.47):
 * <ul>
 *   <li>a type read from a jar: {@link FileSystemNotFoundException}, the jar's URI being no default file system path;
 *   <li>a type read from a directory: {@code null}. The IDE builder reads the class files of the project's output
 *       folders with no URI, so JDT has no file to give: the main sources' classes, when it compiles the tests.
 * </ul>
 */
final class EclipseLikeProcessor extends AbstractProcessor {

    private final AbstractProcessor delegate;

    EclipseLikeProcessor(AbstractProcessor delegate) {
        this.delegate = delegate;
    }

    @Override
    public synchronized void init(ProcessingEnvironment env) {
        super.init(env);
        var elements = env.getElementUtils();
        var eclipseElements = (Elements) Proxy.newProxyInstance(Elements.class.getClassLoader(),
                new Class<?>[] {Elements.class}, (proxy, method, args) -> {
                    var value = invoke(method, elements, args);
                    if ("getFileObjectOf".equals(method.getName()) && value instanceof JavaFileObject file
                            && file.getKind() == JavaFileObject.Kind.CLASS) {
                        if (!"file".equals(file.toUri().getScheme())) {
                            throw new FileSystemNotFoundException();
                        }
                        return null;
                    }
                    return value;
                });
        var wrapped = (ProcessingEnvironment) Proxy.newProxyInstance(ProcessingEnvironment.class.getClassLoader(),
                new Class<?>[] {ProcessingEnvironment.class}, (proxy, method, args) ->
                        "getElementUtils".equals(method.getName()) ? eclipseElements : invoke(method, env, args));
        delegate.init(wrapped);
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        delegate.process(annotations, roundEnv);
        return false;
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return delegate.getSupportedAnnotationTypes();
    }

    @Override
    public Set<String> getSupportedOptions() {
        return delegate.getSupportedOptions();
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return delegate.getSupportedSourceVersion();
    }
}
