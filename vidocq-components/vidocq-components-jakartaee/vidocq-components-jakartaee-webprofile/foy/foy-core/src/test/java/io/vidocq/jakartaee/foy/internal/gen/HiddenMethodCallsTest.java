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
package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.spi.gen.MethodCalls;
import io.vidocq.jakartaee.foy.spi.gen.MethodReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.lang.module.ModuleFinder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The generated class that calls methods the build generated no call of. */
class HiddenMethodCallsTest {

    public static class Parent {
        protected String inherited(Object any) {
            return "inherited " + any;
        }
    }

    public static class Target extends Parent {
        private int sum;

        void add(int a, long b) {
            sum += (int) (a + b);
        }

        public int sum() {
            return sum;
        }

        static String joined(String... parts) {
            return String.join("+", parts);
        }

        public void fail() throws IOException {
            throw new IOException("as it is");
        }
    }

    private static MethodReference method(String name, Class<?> returned, Class<?>... parameters) {
        return new MethodReference(Target.class, name, MethodType.methodType(returned, parameters), false);
    }

    @Test
    void eachMethodIsCalledByItsIndex() throws Throwable {
        MethodCalls calls = HiddenMethodCalls.of(Target.class, List.of(method("add", void.class, int.class, long.class),
                method("sum", int.class), method("inherited", String.class, Object.class)));
        var target = new Target();

        assertNull(calls.call(0, target, new Object[] {3, 4L}));
        assertEquals(7, calls.call(1, target, new Object[0]));
        assertEquals("inherited x", calls.call(2, target, new Object[] {"x"}));
        assertThrows(IllegalArgumentException.class, () -> calls.call(3, target, new Object[0]));
        assertThrows(IllegalArgumentException.class, () -> calls.call(-1, target, new Object[0]));
    }

    @Test
    void aStaticMethodNeedsNoTargetAndItsArrayIsOneArgument() throws Throwable {
        MethodCalls calls = HiddenMethodCalls.of(Target.class, List.of(new MethodReference(Target.class, "joined",
                MethodType.methodType(String.class, String[].class), true)));

        assertEquals("a+b", calls.call(0, null, new Object[] {new String[] {"a", "b"}}));
    }

    @Test
    void whatTheMethodThrowsIsThrownAsItIs() throws Exception {
        MethodCalls calls = HiddenMethodCalls.of(Target.class, List.of(method("fail", void.class)));

        assertEquals("as it is", assertThrows(IOException.class,
                () -> calls.call(0, new Target(), new Object[0])).getMessage());
    }

    @Test
    void aClassWithoutSuchAMethodIsRefused() {
        var missing = List.of(method("missing", void.class));

        var refused = assertThrows(IllegalAccessException.class, () -> HiddenMethodCalls.of(Target.class, missing));

        assertTrue(refused.getMessage().contains(Target.class.getName() + ".missing"), refused::getMessage);
    }

    /** A package open to Foy, or exported with a public class: called; a closed one: refused, with what to write. */
    @Test
    void thePackageOfANamedModuleIsOpenOrExported(@TempDir Path tmp) throws Throwable {
        ModuleLayer layer = layer(tmp);
        for (String visible : List.of("opened", "exported")) {
            Class<?> type = layer.findLoader("test.calls").loadClass(visible + ".Hello");
            Object target = type.getConstructor().newInstance();
            var hello = new MethodReference(type, "hello", MethodType.methodType(String.class, String.class), false);

            assertEquals("hello x", HiddenMethodCalls.of(type, List.of(hello)).call(0, target, new Object[] {"x"}));
        }
        Class<?> closed = layer.findLoader("test.calls").loadClass("closed.Hello");
        var hello = List.of(new MethodReference(closed, "hello", MethodType.methodType(String.class, String.class),
                false));

        var refused = assertThrows(IllegalAccessException.class, () -> HiddenMethodCalls.of(closed, hello));

        assertTrue(refused.getMessage().contains("opens closed to io.vidocq.jakartaee.foy.core"), refused::getMessage);
    }

    private static ModuleLayer layer(Path tmp) throws IOException {
        Path classes = Files.createDirectories(tmp.resolve("classes"));
        List<String> arguments = new ArrayList<>(List.of("-d", classes.toString()));
        arguments.add(Files.writeString(tmp.resolve("module-info.java"),
                "module test.calls { opens opened; exports exported; }").toString());
        for (String name : List.of("opened", "exported", "closed")) {
            arguments.add(Files.writeString(Files.createDirectories(tmp.resolve(name)).resolve("Hello.java"),
                    "package " + name + "; public class Hello { public String hello(String who) "
                            + "{ return \"hello \" + who; } }").toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        var configuration = ModuleLayer.boot().configuration()
                .resolve(ModuleFinder.of(classes), ModuleFinder.of(), Set.of("test.calls"));
        return ModuleLayer.boot().defineModulesWithOneLoader(configuration, ClassLoader.getPlatformClassLoader());
    }
}
