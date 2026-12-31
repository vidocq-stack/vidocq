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
package io.vidocq.jakartaee.champollion.protobuf.codegen;

import io.vidocq.jakartaee.champollion.protobuf.Descriptors;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Java source code emitter from a {@link Descriptors.FileDescriptor}.
 *
 * <p>A {@code .java} file is emitted for each top-level {@link Descriptors.Descriptor}
 * in the file. Nested messages and enums are rendered as nested Java types
 * (implicit static records). Each record implements
 * {@code io.vidocq.jakartaee.champollion.protobuf.Message} and carries the annotations
 * {@code @ProtobufMessage(fullName)} and {@code @ProtobufField(number, type)}.</p>
 *
 * <p>Spec: <a href="https://protobuf.dev/reference/protobuf/proto3-spec/">Proto3 Language Spec</a>
 * and the M1.3 runtime contract ({@code Protobuf.parser(Class)}).</p>
 *
 * <p>The generated code is intentionally compilable by standard {@code javac}
 * (no preview feature, no proprietary extension) and introduces no external
 * dependency on the Champollion runtime.</p>
 */
public final class JavaEmitter {

    // Java primitive names shared by the type mapping and the boxing table.
    private static final String JAVA_FLOAT = "float";
    private static final String JAVA_DOUBLE = "double";
    private static final String JAVA_BOOLEAN = "boolean";
    /** Closes a generated block and leaves a blank line after it. */
    private static final String END_BLOCK = "}\n\n";

    private final String javaPackage;
    private final boolean staticParser;

    /**
     * @param javaPackage Java package in which to place the emitted sources.
     *                    Distinct from the proto {@code package} (used for the fullName).
     */
    public JavaEmitter(String javaPackage) {
        this(javaPackage, false);
    }

    /**
     * @param javaPackage  Target Java package for the emitted sources.
     * @param staticParser If {@code true}, each emitted record also carries
     *                     {@code @ProtobufStatic} — the M3.1 APT will then
     *                     produce a zero-reflection, ServiceLoader-discoverable parser.
     */
    public JavaEmitter(String javaPackage, boolean staticParser) {
        this.javaPackage = Objects.requireNonNull(javaPackage, "javaPackage");
        this.staticParser = staticParser;
    }

    /**
     * Emits a {@code Map} {@code className → source} for each top-level type
     * in the file. The key is the {@link Class#getName() Java FQN}; the value is the
     * full source (including {@code package} and imports).
     */
    public Map<String, String> emit(Descriptors.FileDescriptor file) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Descriptors.Descriptor d : file.messageTypes()) {
            out.put(javaPackage + "." + d.name(), emitMessageFile(d));
        }
        for (Descriptors.EnumDescriptor e : file.enumTypes()) {
            out.put(javaPackage + "." + e.name(), emitEnumFile(e));
        }
        for (Descriptors.ServiceDescriptor s : file.services()) {
            out.put(javaPackage + "." + s.name(), emitServiceFile(s));
        }
        return out;
    }

    // ============================================================ Service

    private String emitServiceFile(Descriptors.ServiceDescriptor s) {
        StringBuilder sb = new StringBuilder(1024);
        appendPackage(sb);
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.ProtobufRpc;\n");
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.ProtobufService;\n\n");
        sb.append("@ProtobufService(\"").append(s.fullName()).append("\")\n");
        sb.append("public interface ").append(s.name()).append(" {\n");
        for (Descriptors.MethodDescriptor m : s.methods()) {
            sb.append('\n');
            sb.append("    @ProtobufRpc(value = \"").append(m.name()).append('"');
            if (m.clientStreaming()) sb.append(", clientStreaming = true");
            if (m.serverStreaming()) sb.append(", serverStreaming = true");
            sb.append(")\n");
            String input = simpleNameForReference(m.inputType());
            String output = simpleNameForReference(m.outputType());
            // Unary only for M2.6. Streaming is exposed through the
            // signature with byte[] types (opaque channel) while waiting for a
            // stable abstraction type (Flow.Publisher in M2.7).
            if (m.isUnary()) {
                sb.append("    ").append(output).append(' ')
                        .append(decapitalize(m.name())).append("(")
                        .append(input).append(" request);\n");
            } else {
                sb.append("    // TODO M2.7 — streaming (clientStreaming=")
                        .append(m.clientStreaming()).append(", serverStreaming=")
                        .append(m.serverStreaming()).append(")\n");
                sb.append("    java.util.concurrent.Flow.Publisher<byte[]> ")
                        .append(decapitalize(m.name())).append("(")
                        .append("java.util.concurrent.Flow.Publisher<byte[]> request);\n");
            }
        }
        sb.append("}\n");
        return sb.toString();
    }

    private static String decapitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    // ============================================================ Message

    private String emitMessageFile(Descriptors.Descriptor d) {
        StringBuilder sb = new StringBuilder(2048);
        appendPackage(sb);
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.FieldType;\n");
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.Message;\n");
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.ProtobufField;\n");
        sb.append("import io.vidocq.jakartaee.champollion.protobuf.ProtobufMessage;\n");
        if (staticParser) {
            sb.append("import io.vidocq.jakartaee.champollion.protobuf.ProtobufStatic;\n");
        }
        sb.append("import java.util.List;\n\n");
        emitMessageType(sb, d, "");
        return sb.toString();
    }

    private void emitMessageType(StringBuilder sb, Descriptors.Descriptor d, String indent) {
        if (staticParser) {
            sb.append(indent).append("@ProtobufStatic\n");
        }
        sb.append(indent).append("@ProtobufMessage(\"").append(d.fullName()).append("\")\n");
        sb.append(indent).append("public record ").append(d.name()).append("(\n");
        for (int i = 0; i < d.fields().size(); i++) {
            Descriptors.FieldDescriptor f = d.fields().get(i);
            sb.append(indent).append("        @ProtobufField(number = ").append(f.number())
                    .append(", type = FieldType.").append(f.type().name());
            if (f.isRepeated() && f.type().packable() && !f.packed()) {
                sb.append(", packed = false");
            }
            if (f.containingOneof() != null) {
                sb.append(", explicitPresence = true, oneofGroup = \"").append(f.containingOneof()).append('"');
            }
            sb.append(") ");
            sb.append(javaTypeOf(f)).append(' ').append(safeIdent(f.name()));
            if (i < d.fields().size() - 1) sb.append(',');
            sb.append('\n');
        }
        sb.append(indent).append(") implements Message {");
        Map<String, List<Descriptors.FieldDescriptor>> oneofs = oneofsOf(d);
        if (oneofs.isEmpty() && d.nestedMessageTypes().isEmpty() && d.nestedEnumTypes().isEmpty()) {
            sb.append("}\n");
            return;
        }
        sb.append("\n\n");
        String childIndent = indent + "    ";
        if (!oneofs.isEmpty()) {
            emitOneofs(sb, d, oneofs, childIndent);
        }
        for (Descriptors.Descriptor n : d.nestedMessageTypes()) {
            emitMessageType(sb, n, childIndent);
            sb.append('\n');
        }
        for (Descriptors.EnumDescriptor e : d.nestedEnumTypes()) {
            emitEnumType(sb, e, childIndent);
            sb.append('\n');
        }
        sb.append(indent).append("}\n");
    }

    // ============================================================ Oneof

    /** The members of each {@code oneof} of {@code d}, by oneof name, in declaration order. */
    private static Map<String, List<Descriptors.FieldDescriptor>> oneofsOf(Descriptors.Descriptor d) {
        Map<String, List<Descriptors.FieldDescriptor>> oneofs = new LinkedHashMap<>();
        for (Descriptors.FieldDescriptor f : d.fields()) {
            if (f.containingOneof() != null) {
                oneofs.computeIfAbsent(f.containingOneof(), _ -> new ArrayList<>()).add(f);
            }
        }
        return oneofs;
    }

    /**
     * The API of the oneofs of a record (proto3 §oneof): a compact constructor that refuses two members set in the
     * same oneof, and for each oneof an enum {@code <Name>Case} with a method {@code <name>Case()} that names the
     * member set, {@code <NAME>_NOT_SET} when none is.
     */
    private static void emitOneofs(StringBuilder sb, Descriptors.Descriptor d,
                                   Map<String, List<Descriptors.FieldDescriptor>> oneofs, String indent) {
        if (oneofs.values().stream().anyMatch(members -> members.size() > 1)) {
            sb.append(indent).append("public ").append(d.name()).append(" {\n");
            for (Map.Entry<String, List<Descriptors.FieldDescriptor>> oneof : oneofs.entrySet()) {
                emitOneofCheck(sb, oneof.getKey(), oneof.getValue(), indent + "    ");
            }
            sb.append(indent).append(END_BLOCK);
        }
        for (Map.Entry<String, List<Descriptors.FieldDescriptor>> oneof : oneofs.entrySet()) {
            emitOneofCase(sb, oneof.getKey(), oneof.getValue(), indent);
        }
    }

    /** The statement of the compact constructor that refuses two members of {@code oneof} set. */
    private static void emitOneofCheck(StringBuilder sb, String oneof,
                                       List<Descriptors.FieldDescriptor> members, String indent) {
        if (members.size() < 2) return;
        sb.append(indent).append("if (");
        for (int i = 0; i < members.size(); i++) {
            if (i > 0) sb.append(" + ");
            sb.append('(').append(safeIdent(members.get(i).name())).append(" != null ? 1 : 0)");
        }
        sb.append(" > 1) {\n");
        sb.append(indent).append("    throw new IllegalArgumentException(\"At most one member of oneof '")
                .append(oneof).append("' can be set\");\n");
        sb.append(indent).append("}\n");
    }

    /** The {@code <Name>Case} enum of {@code oneof} and its {@code <name>Case()} method. */
    private static void emitOneofCase(StringBuilder sb, String oneof,
                                      List<Descriptors.FieldDescriptor> members, String indent) {
        String body = indent + "    ";
        String caseType = upperCamel(oneof) + "Case";
        String notSet = upperSnake(oneof) + "_NOT_SET";
        sb.append(indent).append("/** The member of oneof {@code ").append(oneof).append("} that is set. */\n");
        sb.append(indent).append("public enum ").append(caseType).append(" {\n");
        for (Descriptors.FieldDescriptor member : members) {
            sb.append(body).append(upperSnake(member.name())).append(",\n");
        }
        sb.append(body).append(notSet).append(";\n");
        sb.append(indent).append(END_BLOCK);
        sb.append(indent).append("public ").append(caseType).append(' ')
                .append(decapitalize(caseType)).append("() {\n");
        for (Descriptors.FieldDescriptor member : members) {
            sb.append(body).append("if (").append(safeIdent(member.name())).append(" != null) return ")
                    .append(caseType).append('.').append(upperSnake(member.name())).append(";\n");
        }
        sb.append(body).append("return ").append(caseType).append('.').append(notSet).append(";\n");
        sb.append(indent).append(END_BLOCK);
    }

    /** {@code test_oneof} → {@code TestOneof}, {@code kind} → {@code Kind}. */
    private static String upperCamel(String protoName) {
        String camel = Descriptors.toJsonName(protoName);
        return camel.isEmpty() ? camel : Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }

    /** {@code string_value} or {@code stringValue} → {@code STRING_VALUE}. */
    private static String upperSnake(String protoName) {
        StringBuilder sb = new StringBuilder(protoName.length() + 4);
        for (int i = 0; i < protoName.length(); i++) {
            char c = protoName.charAt(i);
            if (Character.isUpperCase(c) && i > 0 && protoName.charAt(i - 1) != '_') sb.append('_');
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    // ============================================================ Enum

    private String emitEnumFile(Descriptors.EnumDescriptor e) {
        StringBuilder sb = new StringBuilder(512);
        appendPackage(sb);
        emitEnumType(sb, e, "");
        return sb.toString();
    }

    /** Package declaration that opens every emitted source file. */
    private void appendPackage(StringBuilder sb) {
        sb.append("package ").append(javaPackage).append(";\n\n");
    }

    private void emitEnumType(StringBuilder sb, Descriptors.EnumDescriptor e, String indent) {
        sb.append(indent).append("public enum ").append(e.name()).append(" {\n");
        List<Descriptors.EnumValueDescriptor> values = e.values();
        for (int i = 0; i < values.size(); i++) {
            sb.append(indent).append("    ").append(values.get(i).name());
            if (i < values.size() - 1) sb.append(',');
            else sb.append(';');
            sb.append('\n');
        }
        sb.append(indent).append("}\n");
    }

    // ============================================================ Type mapping

    private String javaTypeOf(Descriptors.FieldDescriptor f) {
        String base = baseJavaType(f);
        if (f.isRepeated()) return "List<" + boxIfPrimitive(base) + ">";
        // A oneof member is null when it is not set: a primitive cannot say so.
        return f.containingOneof() != null ? boxIfPrimitive(base) : base;
    }

    private String baseJavaType(Descriptors.FieldDescriptor f) {
        return switch (f.type()) {
            case INT32, UINT32, SINT32, FIXED32, SFIXED32 -> "int";
            case INT64, UINT64, SINT64, FIXED64, SFIXED64 -> "long";
            case FLOAT -> JAVA_FLOAT;
            case DOUBLE -> JAVA_DOUBLE;
            case BOOL -> JAVA_BOOLEAN;
            case STRING -> "String";
            case BYTES -> "byte[]";
            case ENUM -> f.enumTypeName() == null ? "Enum<?>" : simpleNameForReference(f.enumTypeName());
            case MESSAGE -> f.messageTypeName() == null ? "Object" : simpleNameForReference(f.messageTypeName());
            case MAP -> "java.util.Map<Object,Object>";
        };
    }

    private static String boxIfPrimitive(String t) {
        return switch (t) {
            case "int" -> "Integer";
            case "long" -> "Long";
            case JAVA_FLOAT -> "Float";
            case JAVA_DOUBLE -> "Double";
            case JAVA_BOOLEAN -> "Boolean";
            default -> t;
        };
    }

    /**
     * Translates a {@code fullName} descriptor into a Java reference usable
     * in the current file: for a nested type, the user writes
     * {@code Outer.Inner}; for a top-level sibling, just {@code Sibling}.
     */
    private String simpleNameForReference(String fullName) {
        // Strip any package prefix (before the first uppercase letter).
        // Proto3 rule: full names read {package}.{Type}.{Nested}, so
        // we keep the last sequence of names starting with an uppercase letter.
        String[] segs = fullName.split("\\.", -1); // empty segments are skipped below
        int start = 0;
        for (int i = 0; i < segs.length; i++) {
            if (!segs[i].isEmpty() && Character.isUpperCase(segs[i].charAt(0))) {
                start = i;
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < segs.length; i++) {
            if (!sb.isEmpty()) sb.append('.');
            sb.append(segs[i]);
        }
        return sb.toString();
    }

    /** Java reserved keywords and literals, and the contextual keywords an identifier cannot take.
     *  One text rather than one literal per word: several words are also type names. */
    private static final java.util.Set<String> JAVA_KEYWORDS = java.util.Set.of((
            "abstract assert boolean break byte case catch char class const continue default do double"
            + " else enum extends final finally float for goto if implements import instanceof int"
            + " interface long native new package private protected public return short static strictfp"
            + " super switch synchronized this throw throws transient try void volatile while true false"
            + " null record sealed permits non-sealed yield").split(" "));

    /** Java reserved keywords: we suffix an underscore. */
    private static String safeIdent(String name) {
        return JAVA_KEYWORDS.contains(name) ? name + "_" : name;
    }
}
