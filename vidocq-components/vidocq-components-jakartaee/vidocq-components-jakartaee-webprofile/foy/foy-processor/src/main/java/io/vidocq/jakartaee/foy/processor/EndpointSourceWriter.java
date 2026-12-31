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

import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Emits the members that make a companion an {@code AnnotatedEndpoint}, for an {@link EndpointModel}. */
final class EndpointSourceWriter {

    private static final String GEN = "io.vidocq.jakartaee.foy.spi.gen.";
    private static final String DESCRIPTOR = GEN + "EndpointDescriptor";

    private EndpointSourceWriter() {
    }

    /** Appends the descriptor of {@code endpoint} and the calls of its methods on a {@code type}. */
    static void append(StringBuilder sb, EndpointModel endpoint, String type) {
        sb.append("    private static final ").append(DESCRIPTOR).append(" ENDPOINT = new ").append(DESCRIPTOR)
                .append('(').append(endpoint.path() == null ? "null" : ComponentSourceWriter.literal(endpoint.path()))
                .append(", java.util.List.of(").append(ComponentSourceWriter.literals(endpoint.subprotocols()))
                .append("), ").append(classes(endpoint.encoders())).append(", ").append(classes(endpoint.decoders()))
                .append(", ").append(endpoint.configurator() == null ? "null" : endpoint.configurator() + ".class")
                .append(",\n            ").append(list(endpoint.methods(), EndpointSourceWriter::method)).append(");\n");
        sb.append("    @Override public ").append(DESCRIPTOR).append(" endpoint() { return ENDPOINT; }\n");
        sb.append("    @SuppressWarnings({\"unchecked\", \"rawtypes\"})\n");
        sb.append("    @Override public Object call(int method, Object target, Object[] arguments) throws Throwable {\n");
        sb.append("        switch (method) {\n");
        for (int i = 0; i < endpoint.methods().size(); i++) {
            sb.append("            case ").append(i).append(" -> { ").append(call(endpoint.methods().get(i), type))
                    .append(" }\n");
        }
        sb.append("            default -> throw new IllegalArgumentException(\"no method \" + method);\n");
        sb.append("        }\n    }\n");
    }

    private static String call(EndpointModel.Method method, String type) {
        String on = method.declaring() != null ? method.declaring() : "((" + type + ") target)";
        String call = on + "." + method.name() + IntStream.range(0, method.parameters().size())
                .mapToObj(i -> "(" + method.parameters().get(i).type() + ") arguments[" + i + "]")
                .collect(Collectors.joining(", ", "(", ")"));
        return method.returnType().equals("void") ? call + "; return null;" : "return " + call + ";";
    }

    private static String method(EndpointModel.Method method) {
        return "new " + DESCRIPTOR + ".Method(" + ComponentSourceWriter.literal(method.name()) + ", " + DESCRIPTOR
                + ".Kind." + method.kind() + ", " + method.maxMessageSize() + "L, " + method.returnType() + ".class, "
                + list(method.parameters(), EndpointSourceWriter::parameter) + ")";
    }

    private static String parameter(EndpointModel.Parameter parameter) {
        return "new " + DESCRIPTOR + ".Parameter(" + DESCRIPTOR + ".Role." + parameter.role() + ", "
                + parameter.type() + ".class, "
                + (parameter.name() == null ? "null" : ComponentSourceWriter.literal(parameter.name())) + ")";
    }

    private static String classes(List<String> names) {
        return list(names, name -> name + ".class");
    }

    private static <T> String list(List<T> values, Function<T, String> expression) {
        return values.stream().map(expression).collect(Collectors.joining(", ", "java.util.List.of(", ")"));
    }
}
