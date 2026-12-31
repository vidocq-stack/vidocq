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
package io.vidocq.jakartaee.noether.jpa.core.jdbc.type;

import io.vidocq.jakartaee.noether.jpa.core.access.Handles;
import io.vidocq.jakartaee.noether.jpa.core.model.AccessKind;
import io.vidocq.jakartaee.noether.jpa.core.model.BasicAttribute;
import io.vidocq.jakartaee.noether.jpa.core.model.ValueConversion;
import io.vidocq.jakartaee.noether.jpa.core.spi.ManagedAccess;
import io.vidocq.jakartaee.noether.jpa.dialect.Dialect;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.TemporalType;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.invoke.MethodHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Year;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The {@link ValueBinder}s of the basic attributes of one persistence unit (§2.8 and the 3.2 additions, §3.9
 * converters, §11.1.18 enums, §11.1.53 legacy temporals), with the standard JDBC 4.2 mappings. A dialect will be able
 * to replace the mapping of a type its database stores differently (UUID, Instant) once its SPI is settled (D4).
 *
 * <p>Converters are instantiated once per unit and shared by every attribute that uses them.
 */
public final class ValueBinders {

    @FunctionalInterface
    private interface Writer {
        void write(PreparedStatement statement, int index, Object value) throws SQLException;
    }

    @FunctionalInterface
    private interface Reader {
        Object read(ResultSet results, int column) throws SQLException;
    }

    /** A JDBC mapping: {@code NULL} is bound with {@code sqlType}, any other value through {@code writer}. */
    private record Simple(int sqlType, Writer writer, Reader reader) implements ValueBinder {
        @Override
        public void bind(Dialect dialect, PreparedStatement statement, int index, Object value) throws SQLException {
            if (value == null) {
                statement.setNull(index, sqlType);
            } else {
                writer.write(statement, index, value);
            }
        }

        @Override
        public Object read(ResultSet results, int column) throws SQLException {
            return reader.read(results, column);
        }
    }

    /**
     * A converted attribute: the converter stands between the attribute and the binder of its database type. What a
     * conversion method throws is wrapped in a {@link PersistenceException} (§3.9), which marks the transaction.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private record Converted(AttributeConverter converter, ValueBinder column) implements ValueBinder {
        @Override public boolean converted() { return true; }
        @Override
        public void bind(Dialect dialect, PreparedStatement statement, int index, Object value) throws SQLException {
            Object converted;
            try {
                converted = converter.convertToDatabaseColumn(value);
            } catch (RuntimeException e) {
                throw failed("convertToDatabaseColumn", e);
            }
            column.bind(dialect, statement, index, converted);
        }

        @Override
        public Object read(ResultSet results, int column) throws SQLException {
            Object value = this.column.read(results, column);
            try {
                return converter.convertToEntityAttribute(value);
            } catch (RuntimeException e) {
                throw failed("convertToEntityAttribute", e);
            }
        }

        private PersistenceException failed(String method, RuntimeException cause) {
            return new PersistenceException("The converter " + converter.getClass().getName() + " failed in " + method + ": "
                + cause.getMessage(), cause);
        }
    }

    /** An enum stored as the value of its {@code @EnumeratedValue} field (3.2). */
    private record ByEnumeratedValue(Class<?> type, Map<Object, Object> valueOf, Map<Object, Object> constantOf, ValueBinder column)
            implements ValueBinder {
        @Override
        public void bind(Dialect dialect, PreparedStatement statement, int index, Object value) throws SQLException {
            column.bind(dialect, statement, index, value == null ? null : valueOf.get(value));
        }

        @Override
        public Object read(ResultSet results, int column) throws SQLException {
            Object value = this.column.read(results, column);
            if (value == null) {
                return null;
            }
            Object constant = constantOf.get(value);
            if (constant == null) {
                throw new PersistenceException("The value " + value + " read from the database is not the enumerated value of a "
                    + "constant of " + type.getName());
            }
            return constant;
        }
    }

    /**
     * A {@link UUID}, bound as the dialect stores it; read back from the driver's native type or from text, which an
     * application may store it as (the TCK does: {@code VARCHAR}).
     */
    private static final ValueBinder UUID_BINDER = new ValueBinder() {
        @Override
        public void bind(Dialect dialect, PreparedStatement statement, int index, Object value) throws SQLException {
            if (value == null) {
                statement.setNull(index, Types.OTHER);
            } else {
                dialect.bindUuid(statement, index, (UUID) value);
            }
        }

        @Override
        public Object read(ResultSet results, int column) throws SQLException {
            return switch (results.getObject(column)) {
                case null -> null;
                case UUID uuid -> uuid;
                case Object other -> UUID.fromString(other.toString().trim());
            };
        }
    };

    /** The system property that extends the classes a serialized attribute may read back. */
    static final String SERIALIZATION_ALLOW = "io.vidocq.noether.serialization.allow";
    private static final Set<String> JDK_ROOTS = Set.of("java", "javax", "jdk", "sun", "com.sun");

    private final ClassLoader loader;
    private final Map<Class<?>, AttributeConverter<?, ?>> converters = new ConcurrentHashMap<>();
    private final GeneratedCode generated;
    private final List<String> allowedPrefixes;

    public ValueBinders(ClassLoader loader) {
        this(loader, GeneratedCode.NONE);
    }

    /**
     * Binders that instantiate a converter, and read the enumerated value of an enum, through the access
     * noether-jpa-processor generated for its class when there is one: a package that is neither exported nor
     * opened then needs no {@code opens} (BUG-20261114-01, BUG-20261114-02). Reads {@value #SERIALIZATION_ALLOW} and
     * throws a {@link PersistenceException} when one of its entries is refused (see {@link #allowedPrefixes}).
     */
    public ValueBinders(ClassLoader loader, GeneratedCode generated) {
        this(loader, generated, System.getProperty(SERIALIZATION_ALLOW));
    }

    /** Binders whose serialized attributes also read back what {@code serializationAllow} names. */
    ValueBinders(ClassLoader loader, GeneratedCode generated, String serializationAllow) {
        this.loader = loader;
        this.generated = generated;
        this.allowedPrefixes = allowedPrefixes(serializationAllow);
    }

    /** The access noether-jpa-processor generated for a class, matched by the attributes it lists. */
    @FunctionalInterface
    public interface GeneratedCode {
        /** No generated code: every class goes through the start-time path. */
        GeneratedCode NONE = (type, attributes) -> Optional.empty();

        Optional<ManagedAccess> find(Class<?> type, List<String> attributes);
    }

    /** The binder of {@code attribute}. */
    public ValueBinder of(BasicAttribute attribute) {
        Class<?> type = attribute.javaType();
        return switch (attribute.conversion()) {
            case ValueConversion.Converted(Class<?> converter, Class<?> databaseType) ->
                new Converted(converter(converter), of(databaseType));
            case ValueConversion.EnumOrdinal() -> ordinal(type);
            case ValueConversion.EnumString() -> byName(type);
            case ValueConversion.EnumByValue(String field, Class<?> valueType) -> byEnumeratedValue(type, field, valueType);
            case ValueConversion.Temporal(TemporalType temporal) -> legacyTemporal(type, temporal);
            case ValueConversion.None() -> attribute.lob() ? lob(type) : of(type);
        };
    }

    /** The shared instance of a converter class, applied to the untyped values of an attribute and of its column. */
    @SuppressWarnings("unchecked")
    public AttributeConverter<Object, Object> converter(Class<?> converterClass) {
        return (AttributeConverter<Object, Object>) converters.computeIfAbsent(converterClass, c -> (AttributeConverter<?, ?>) generated.find(c, List.of())
            .map(ManagedAccess::instantiate).orElseGet(() -> Handles.newInstance(c)));
    }

    // ---- types without conversion -----------------------------------------------------------------------

    private ValueBinder of(Class<?> type) {
        ValueBinder binder = standard(type);
        if (binder != null) {
            return binder;
        }
        if (type.isEnum()) {
            return ordinal(type);
        }
        if (serializes(type)) {
            return serialized(type);
        }
        throw new PersistenceException("Noether cannot store a value of type " + type.getName() + ": it is neither a basic type, "
            + "serializable, nor converted (§2.8)");
    }

    /**
     * Whether the values of {@code type}, without a conversion, are stored in their serialized form, the bytes of a
     * binary column: any {@link Serializable} type that is neither an enum nor one JDBC has a mapping for (§2.6).
     */
    public static boolean serializes(Class<?> type) {
        return standard(type) == null && !type.isEnum() && Serializable.class.isAssignableFrom(type);
    }

    private static ValueBinder standard(Class<?> type) {
        ValueBinder binder = primitive(type);
        if (binder == null) {
            binder = textOrNumber(type);
        }
        return binder != null ? binder : temporal(type);
    }

    /** The primitive numbers and booleans, and their wrappers; {@code null} for another type. */
    private static ValueBinder primitive(Class<?> type) {
        boolean primitive = type.isPrimitive();
        if (type == int.class || type == Integer.class) {
            return new Simple(Types.INTEGER, (s, i, v) -> s.setInt(i, (Integer) v),
                (r, c) -> nullable(r, r.getInt(c), primitive));
        }
        if (type == long.class || type == Long.class) {
            return new Simple(Types.BIGINT, (s, i, v) -> s.setLong(i, (Long) v),
                (r, c) -> nullable(r, r.getLong(c), primitive));
        }
        if (type == boolean.class || type == Boolean.class) {
            return new Simple(Types.BOOLEAN, (s, i, v) -> s.setBoolean(i, (Boolean) v),
                (r, c) -> nullable(r, r.getBoolean(c), primitive));
        }
        if (type == short.class || type == Short.class) {
            return new Simple(Types.SMALLINT, (s, i, v) -> s.setShort(i, (Short) v),
                (r, c) -> nullable(r, r.getShort(c), primitive));
        }
        if (type == byte.class || type == Byte.class) {
            return new Simple(Types.TINYINT, (s, i, v) -> s.setByte(i, (Byte) v),
                (r, c) -> nullable(r, r.getByte(c), primitive));
        }
        if (type == double.class || type == Double.class) {
            return new Simple(Types.DOUBLE, (s, i, v) -> s.setDouble(i, (Double) v),
                (r, c) -> nullable(r, r.getDouble(c), primitive));
        }
        if (type == float.class || type == Float.class) {
            return new Simple(Types.REAL, (s, i, v) -> s.setFloat(i, (Float) v),
                (r, c) -> nullable(r, r.getFloat(c), primitive));
        }
        return null;
    }

    /** Characters, strings, big numbers and byte arrays; {@code null} for another type. */
    private static ValueBinder textOrNumber(Class<?> type) {
        if (type == String.class) {
            return new Simple(Types.VARCHAR, (s, i, v) -> s.setString(i, (String) v), ResultSet::getString);
        }
        if (type == char.class || type == Character.class) {
            boolean primitive = type.isPrimitive();
            return new Simple(Types.CHAR, (s, i, v) -> s.setString(i, String.valueOf((char) (Character) v)),
                (r, c) -> character(r.getString(c), primitive));
        }
        if (type == BigDecimal.class) {
            return new Simple(Types.NUMERIC, (s, i, v) -> s.setBigDecimal(i, (BigDecimal) v), ResultSet::getBigDecimal);
        }
        if (type == BigInteger.class) {
            return new Simple(Types.NUMERIC, (s, i, v) -> s.setBigDecimal(i, new BigDecimal((BigInteger) v)),
                (r, c) -> bigInteger(r.getBigDecimal(c)));
        }
        if (type == byte[].class) {
            return new Simple(Types.VARBINARY, (s, i, v) -> s.setBytes(i, (byte[]) v), ResultSet::getBytes);
        }
        if (type == Byte[].class) {
            return new Simple(Types.VARBINARY, (s, i, v) -> s.setBytes(i, unboxed((Byte[]) v)), (r, c) -> boxed(r.getBytes(c)));
        }
        if (type == char[].class) {
            return new Simple(Types.VARCHAR, (s, i, v) -> s.setString(i, new String((char[]) v)),
                (r, c) -> characters(r.getString(c)));
        }
        if (type == Character[].class) {
            return new Simple(Types.VARCHAR, (s, i, v) -> s.setString(i, unboxed((Character[]) v)),
                (r, c) -> boxedCharacters(r.getString(c)));
        }
        return null;
    }

    /** A character column read back: its first character; an empty or {@code NULL} one is {@code '\0'} for a primitive. */
    private static Object character(String value, boolean primitive) {
        if (value == null || value.isEmpty()) {
            return primitive ? '\0' : null;
        }
        return value.charAt(0);
    }

    private static BigInteger bigInteger(BigDecimal value) {
        return value == null ? null : value.toBigIntegerExact();
    }

    private static char[] characters(String value) {
        return value == null ? null : value.toCharArray();
    }

    private static Character[] boxedCharacters(String value) {
        return value == null ? null : value.chars().mapToObj(ch -> (char) ch).toArray(Character[]::new);
    }

    private static ValueBinder temporal(Class<?> type) {
        if (type == LocalDate.class) {
            return object(Types.DATE, LocalDate.class);
        }
        if (type == LocalTime.class) {
            return object(Types.TIME, LocalTime.class);
        }
        if (type == LocalDateTime.class) {
            return object(Types.TIMESTAMP, LocalDateTime.class);
        }
        if (type == OffsetDateTime.class) {
            return object(Types.TIMESTAMP_WITH_TIMEZONE, OffsetDateTime.class);
        }
        if (type == OffsetTime.class) {
            return object(Types.TIME_WITH_TIMEZONE, OffsetTime.class);
        }
        if (type == UUID.class) {
            return UUID_BINDER;
        }
        if (type == Instant.class) {
            // not a JDBC 4.2 type: a timestamp, read back in the same time zone as it was written
            return new Simple(Types.TIMESTAMP, (s, i, v) -> s.setTimestamp(i, Timestamp.from((Instant) v)),
                (r, c) -> instant(r.getTimestamp(c)));
        }
        if (type == Year.class) {
            return new Simple(Types.INTEGER, (s, i, v) -> s.setInt(i, ((Year) v).getValue()), ValueBinders::year);
        }
        if (type == java.sql.Date.class) {
            return new Simple(Types.DATE, (s, i, v) -> s.setDate(i, (java.sql.Date) v), ResultSet::getDate);
        }
        if (type == java.sql.Time.class) {
            return new Simple(Types.TIME, (s, i, v) -> s.setTime(i, (java.sql.Time) v), ResultSet::getTime);
        }
        if (type == Timestamp.class) {
            return new Simple(Types.TIMESTAMP, (s, i, v) -> s.setTimestamp(i, (Timestamp) v), ResultSet::getTimestamp);
        }
        if (type == Date.class) {
            return legacyTemporal(Date.class, TemporalType.TIMESTAMP);
        }
        if (type == Calendar.class) {
            return legacyTemporal(Calendar.class, TemporalType.TIMESTAMP);
        }
        return null;
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Year year(ResultSet results, int column) throws SQLException {
        int value = results.getInt(column);
        return results.wasNull() ? null : Year.of(value);
    }

    private static ValueBinder object(int sqlType, Class<?> type) {
        return new Simple(sqlType, PreparedStatement::setObject, (r, c) -> r.getObject(c, type));
    }

    /** {@code java.util.Date} and {@code Calendar} (§11.1.53): read back as their own class, not a {@code java.sql} one. */
    @SuppressWarnings("JavaUtilDate") // java.util.Date: a temporal type Jakarta Persistence maps (§2.6, §11.1.53)
    private static ValueBinder legacyTemporal(Class<?> type, TemporalType temporal) {
        Writer writer = switch (temporal) {
            case DATE -> (s, i, v) -> s.setDate(i, new java.sql.Date(millis(v)));
            case TIME -> (s, i, v) -> s.setTime(i, new java.sql.Time(millis(v)));
            case TIMESTAMP -> (s, i, v) -> s.setTimestamp(i, timestamp(v));
        };
        Reader millis = switch (temporal) {
            case DATE -> (r, c) -> {
                java.sql.Date value = r.getDate(c);
                return value == null ? null : value.getTime();
            };
            case TIME -> (r, c) -> {
                java.sql.Time value = r.getTime(c);
                return value == null ? null : value.getTime();
            };
            case TIMESTAMP -> (r, c) -> {
                Timestamp value = r.getTimestamp(c);
                return value == null ? null : value.getTime();
            };
        };
        int sqlType = switch (temporal) {
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
        };
        boolean calendar = Calendar.class.isAssignableFrom(type);
        return new Simple(sqlType, writer, (r, c) -> {
            Long value = (Long) millis.read(r, c);
            if (value == null) {
                return null;
            }
            if (calendar) {
                Calendar result = Calendar.getInstance();
                result.setTimeInMillis(value);
                return result;
            }
            return new Date(value);
        });
    }

    @SuppressWarnings("JavaUtilDate") // java.util.Date: a temporal type Jakarta Persistence maps (§2.6, §11.1.53)
    private static long millis(Object value) {
        return value instanceof Calendar calendar ? calendar.getTimeInMillis() : ((Date) value).getTime();
    }

    private static Timestamp timestamp(Object value) {
        return value instanceof Date date ? Timestamp.from(date.toInstant()) : new Timestamp(millis(value));
    }

    // ---- enums (§11.1.18, @EnumeratedValue) -------------------------------------------------------------

    @SuppressWarnings("EnumOrdinal") // EnumType.ORDINAL stores the ordinal (§11.1.18)
    private static ValueBinder ordinal(Class<?> type) {
        Object[] constants = type.getEnumConstants();
        return new Simple(Types.INTEGER, (s, i, v) -> s.setInt(i, ((Enum<?>) v).ordinal()), (r, c) -> {
            int ordinal = r.getInt(c);
            if (r.wasNull()) {
                return null;
            }
            if (ordinal < 0 || ordinal >= constants.length) {
                throw new PersistenceException("The ordinal " + ordinal + " read from the database is not one of " + type.getName());
            }
            return constants[ordinal];
        });
    }

    private static ValueBinder byName(Class<?> type) {
        Map<String, Object> constants = new HashMap<>();
        for (Object constant : type.getEnumConstants()) {
            constants.put(((Enum<?>) constant).name(), constant);
        }
        return new Simple(Types.VARCHAR, (s, i, v) -> s.setString(i, ((Enum<?>) v).name()), (r, c) -> {
            String name = r.getString(c);
            if (name == null) {
                return null;
            }
            Object constant = constants.get(name);
            if (constant == null) {
                throw new PersistenceException("The name " + name + " read from the database is not a constant of " + type.getName());
            }
            return constant;
        });
    }

    private ValueBinder byEnumeratedValue(Class<?> type, String field, Class<?> valueType) {
        UnaryOperator<Object> enumeratedValue = enumeratedValue(type, field, valueType);
        Map<Object, Object> valueOf = new HashMap<>();
        Map<Object, Object> constantOf = new HashMap<>();
        for (Object constant : type.getEnumConstants()) {
            Object value = enumeratedValue.apply(constant);
            valueOf.put(constant, value);
            if (constantOf.putIfAbsent(value, constant) != null) {
                throw new PersistenceException("Two constants of " + type.getName() + " share the enumerated value " + value);
            }
        }
        return new ByEnumeratedValue(type, Map.copyOf(valueOf), Map.copyOf(constantOf), of(boxed(valueType)));
    }

    /** How the enumerated value of a constant is read: by the generated access of its enum, else by a handle. */
    private UnaryOperator<Object> enumeratedValue(Class<?> type, String field, Class<?> valueType) {
        Optional<ManagedAccess> access = generated.find(type, List.of(field + ":" + AccessKind.FIELD));
        if (access.isPresent()) {
            ManagedAccess enumeration = access.get();
            return constant -> enumeration.get(constant, 0);
        }
        MethodHandle getter = Handles.getter(type, field, valueType);
        return constant -> {
            try {
                return getter.invokeExact(constant);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) {
                throw new PersistenceException("Noether cannot read the enumerated value of " + constant, e);
            }
        };
    }

    // ---- large objects (§11.1.30) -----------------------------------------------------------------------

    /**
     * A {@code @Lob}: a binary one ({@code byte[]}, {@code Byte[]}, a serialized value) goes through a JDBC
     * {@link Blob} — on PostgreSQL a large object, the {@code oid} column of a {@code BLOB}; a character one stays a
     * string, which every driver binds to its {@code CLOB} or {@code TEXT} column.
     */
    private ValueBinder lob(Class<?> type) {
        if (type == byte[].class) {
            return blob(byte[].class::cast, bytes -> bytes);
        }
        if (type == Byte[].class) {
            return blob(value -> unboxed((Byte[]) value), ValueBinders::boxed);
        }
        if (type == String.class || type == char[].class || type == Character[].class || standard(type) != null
                || !Serializable.class.isAssignableFrom(type)) {
            return of(type);
        }
        return blob(ValueBinders::serialize, bytes -> type.cast(deserialize(bytes, type)));
    }

    private static ValueBinder blob(Function<Object, byte[]> toBytes, Function<byte[], Object> fromBytes) {
        return new Simple(Types.BLOB, (s, i, v) -> {
            byte[] bytes = toBytes.apply(v);
            s.setBlob(i, new ByteArrayInputStream(bytes), bytes.length);
        }, (r, c) -> {
            Blob blob = r.getBlob(c);
            if (blob == null) {
                return null;
            }
            try {
                return fromBytes.apply(blob.getBytes(1, Math.toIntExact(blob.length())));
            } finally {
                blob.free();
            }
        });
    }

    // ---- serialized values (§2.8) -----------------------------------------------------------------------

    private ValueBinder serialized(Class<?> type) {
        return new Simple(Types.VARBINARY, (s, i, v) -> s.setBytes(i, serialize(v)), (r, c) -> {
            byte[] bytes = r.getBytes(c);
            return bytes == null ? null : type.cast(deserialize(bytes, type));
        });
    }

    private static byte[] serialize(Object value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        } catch (IOException e) {
            throw new PersistenceException("Noether cannot serialize a value of " + value.getClass().getName(), e);
        }
        return bytes.toByteArray();
    }

    private Object deserialize(byte[] bytes, Class<?> declaredType) {
        try (ObjectInputStream in = new UnitObjectInputStream(new ByteArrayInputStream(bytes), loader,
                new SerializedValueFilter(declaredType, allowedPrefixes, bytes.length))) {
            return in.readObject();
        } catch (IOException | ClassNotFoundException e) {
            throw new PersistenceException("Noether cannot deserialize a value read from the database", e);
        }
    }

    /**
     * The names of {@value #SERIALIZATION_ALLOW}, comma-separated: packages (with or without a final dot) or classes.
     * A blank property names none. Refused, with a {@link PersistenceException} that names the property: an empty
     * entry or one with an empty segment ({@code com.acme..}), a single segment ({@code com}), and under a root of the
     * JDK ({@code java}, {@code javax}, {@code jdk}, {@code sun}, {@code com.sun}) anything but one existing class.
     */
    static List<String> allowedPrefixes(String property) {
        if (property == null || property.isBlank()) {
            return List.of();
        }
        List<String> prefixes = new ArrayList<>();
        int start = 0;
        while (start <= property.length()) {
            int comma = property.indexOf(',', start);
            int end = comma < 0 ? property.length() : comma;
            prefixes.add(allowedPrefix(property.substring(start, end).strip()));
            start = end + 1;
        }
        return List.copyOf(prefixes);
    }

    private static String allowedPrefix(String entry) {
        if (entry.isEmpty()) {
            throw refusedEntry("an empty entry", "name packages or classes");
        }
        String name = entry.endsWith(".") ? entry.substring(0, entry.length() - 1) : entry;
        if (name.isEmpty() || name.startsWith(".") || name.endsWith(".") || name.contains("..")) {
            throw refusedEntry("'" + entry + "'", "a name has no empty segment");
        }
        if (name.indexOf('.') < 0) {
            throw refusedEntry("'" + entry + "'", "a single segment would admit too many packages");
        }
        boolean underJdkRoot = JDK_ROOTS.stream().anyMatch(root -> name.equals(root) || name.startsWith(root + "."));
        if (underJdkRoot && (!name.equals(entry) || !isJdkClass(name))) {
            throw refusedEntry("'" + entry + "'", "under a root of the JDK " + JDK_ROOTS
                    + ", name one existing class, never a package");
        }
        return name;
    }

    /** Whether the JDK holds a class of that name: its class file is a resource of the platform loader, unloaded. */
    private static boolean isJdkClass(String name) {
        return ClassLoader.getPlatformClassLoader().getResource(name.replace('.', '/') + ".class") != null;
    }

    private static PersistenceException refusedEntry(String entry, String rule) {
        return new PersistenceException("The system property " + SERIALIZATION_ALLOW + " names " + entry + ": "
                + rule);
    }

    /**
     * A JEP 290 {@link ObjectInputFilter} for the bytes of one column, a new one per stream: column bytes are untrusted
     * input, so deserialization is bounded in depth, references, array length and stream size, and only an allowlist
     * of classes is accepted:
     * <ul>
     *   <li>the JDK value types and standard collections of {@link #JDK_VALUE_TYPES}, and the enums of the JDK;</li>
     *   <li>the declared attribute type itself;</li>
     *   <li>when the declared type is not a class of the JDK (boot or platform loader; {@code Serializable},
     *       {@code Number} and {@code ArrayList} are): its subtypes, and the classes of its exact package and class
     *       loader, not of its sub-packages;</li>
     *   <li>the packages and classes named by {@code io.vidocq.noether.serialization.allow}, and their sub-packages
     *       and nested classes.</li>
     * </ul>
     * Anything else is rejected. A class that hashes its elements as it is read ({@link #hashesOnRead}) is rejected
     * unless the property names it, even as the declared type: hashing a graph of shared references visits every path
     * through it, which no limit on the size of the stream bounds. None of the default classes hashes on read. Once
     * the property allows one, the filter still refuses a value of more than {@value #MAX_HASH_COLLECTIONS} hash-based
     * collections, but reading a value can then take unbounded time through shared references.
     */
    private static final class SerializedValueFilter implements ObjectInputFilter {
        private static final int MAX_DEPTH = 20;
        private static final long MAX_REFERENCES = 50_000;
        private static final long MAX_ARRAY_LENGTH = 1_000_000;
        private static final int MAX_HASH_COLLECTIONS = 32;

        /**
         * The JDK classes a serialized value may hold, by name: some are private and only appear in the stream (the
         * serial form of {@code java.time}, the time zone of a calendar, the comparators of {@code String} and
         * {@code Collections}). None hashes its elements as it is read.
         */
        private static final Set<String> JDK_VALUE_TYPES = Set.of(
            "java.lang.String", "java.lang.Boolean", "java.lang.Character", "java.lang.Number", "java.lang.Byte",
            "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
            "java.lang.Enum", "java.math.BigDecimal", "java.math.BigInteger",
            "java.time.Ser", "java.time.Instant", "java.time.Duration", "java.time.Period", "java.time.LocalDate",
            "java.time.LocalTime", "java.time.LocalDateTime", "java.time.OffsetTime", "java.time.OffsetDateTime",
            "java.time.ZonedDateTime", "java.time.Year", "java.time.YearMonth", "java.time.MonthDay",
            "java.time.ZoneOffset", "java.time.ZoneRegion",
            "java.util.Date", "java.sql.Date", "java.sql.Time", "java.sql.Timestamp", "java.util.Calendar",
            "java.util.GregorianCalendar", "java.util.TimeZone", "java.util.SimpleTimeZone",
            "sun.util.calendar.ZoneInfo", "java.util.UUID", "java.util.Locale", "java.util.Currency",
            "java.util.ArrayList", "java.util.LinkedList", "java.util.Vector", "java.util.ArrayDeque",
            "java.util.concurrent.CopyOnWriteArrayList", "java.util.TreeMap", "java.util.TreeSet",
            "java.lang.String$CaseInsensitiveComparator", "java.util.Collections$ReverseComparator",
            "java.util.EnumMap", "java.util.EnumSet$SerializationProxy", "java.util.Arrays$ArrayList",
            "java.util.Collections$EmptyList", "java.util.Collections$EmptySet", "java.util.Collections$EmptyMap",
            "java.util.Collections$SingletonList", "java.util.Collections$SingletonSet",
            "java.util.Collections$SingletonMap",
            "java.util.Collections$UnmodifiableCollection", "java.util.Collections$UnmodifiableList",
            "java.util.Collections$UnmodifiableRandomAccessList", "java.util.Collections$UnmodifiableSet",
            "java.util.Collections$UnmodifiableSortedSet", "java.util.Collections$UnmodifiableMap",
            "java.util.Collections$UnmodifiableSortedMap");

        /**
         * What the stream checks once for each hash-based collection it reads: {@code HashMap} and {@code HashSet}
         * (and their linked variants) check their {@code Map.Entry[]} table before they read their elements; the
         * immutable sets and maps are checked once built.
         */
        private static final Set<String> HASH_COLLECTIONS = Set.of("java.util.ImmutableCollections$Set12",
            "java.util.ImmutableCollections$SetN", "java.util.ImmutableCollections$Map1",
            "java.util.ImmutableCollections$MapN");

        /**
         * The JDK classes that hash elements as they are read, and so do their subclasses: {@code HashMap},
         * {@code HashSet} and {@code Hashtable} (with their linked variants and {@code Properties}),
         * {@code ConcurrentHashMap}, the serial form of {@code List.of}, {@code Set.of} and {@code Map.of}, which builds
         * a set or map as it is resolved, and the immutable sets and maps it resolves to.
         */
        private static final Set<String> HASHING_JDK_CLASSES = Set.of("java.util.HashMap", "java.util.HashSet",
            "java.util.Hashtable", "java.util.CollSer",
            "java.util.concurrent.ConcurrentHashMap", "java.util.ImmutableCollections$Set12",
            "java.util.ImmutableCollections$SetN", "java.util.ImmutableCollections$Map1",
            "java.util.ImmutableCollections$MapN");

        /** The element types of the arrays the JDK collections check while they read themselves. */
        private static final Set<String> ARRAY_ONLY_TYPES = Set.of("java.lang.Object", "java.util.Map$Entry");

        private final Class<?> declared;
        private final boolean applicationType;
        private final List<String> allowedPrefixes;
        private final long maxStreamBytes;
        private int hashCollections;

        SerializedValueFilter(Class<?> declaredType, List<String> allowedPrefixes, long maxStreamBytes) {
            Class<?> component = declaredType;
            while (component.isArray()) {
                component = component.getComponentType();
            }
            this.declared = component;
            this.applicationType = !isPlatform(component);
            this.allowedPrefixes = allowedPrefixes;
            this.maxStreamBytes = maxStreamBytes;
        }

        @Override
        public Status checkInput(FilterInfo info) {
            if (info.depth() > MAX_DEPTH || info.references() > MAX_REFERENCES
                    || info.arrayLength() > MAX_ARRAY_LENGTH || info.streamBytes() > maxStreamBytes) {
                return Status.REJECTED;
            }
            Class<?> c = info.serialClass();
            if (c == null) {
                return Status.UNDECIDED;
            }
            if (isHashCollection(c, info.arrayLength())) {
                hashCollections++;
                if (hashCollections > MAX_HASH_COLLECTIONS) {
                    // Thrown, not returned, so that the message reaches the cause of the InvalidClassException.
                    throw new IllegalStateException("Noether reads at most " + MAX_HASH_COLLECTIONS
                            + " hash-based collections in one serialized value");
                }
            }
            boolean array = c.isArray();
            while (c.isArray()) {
                c = c.getComponentType();
            }
            return c.isPrimitive() || (array && ARRAY_ONLY_TYPES.contains(c.getName())) || accepted(c)
                    ? Status.ALLOWED
                    : Status.REJECTED;
        }

        private static boolean isHashCollection(Class<?> c, long arrayLength) {
            return (arrayLength >= 0 && c == Map.Entry[].class) || HASH_COLLECTIONS.contains(c.getName());
        }

        private boolean accepted(Class<?> c) {
            String className = c.getName();
            boolean named = allowedPrefixes.stream().anyMatch(prefix -> under(className, prefix));
            if (hashesOnRead(c)) {
                return named;
            }
            return named
                    || c == declared
                    || JDK_VALUE_TYPES.contains(className)
                    || (c.isEnum() && isPlatform(c))
                    || (applicationType && (declared.isAssignableFrom(c) || samePackage(c)));
        }

        /** Whether reading an instance of {@code c} hashes the elements it holds. */
        private static boolean hashesOnRead(Class<?> c) {
            for (Class<?> type = c; type != null; type = type.getSuperclass()) {
                if (HASHING_JDK_CLASSES.contains(type.getName())) {
                    return true;
                }
            }
            return false;
        }

        private boolean samePackage(Class<?> c) {
            return Objects.equals(c.getClassLoader(), declared.getClassLoader())
                    && c.getPackageName().equals(declared.getPackageName());
        }

        private static boolean under(String className, String prefix) {
            if (!className.startsWith(prefix)) {
                return false;
            }
            if (className.length() == prefix.length()) {
                return true;
            }
            char next = className.charAt(prefix.length());
            return next == '.' || next == '$';
        }

        private static boolean isPlatform(Class<?> c) {
            ClassLoader classLoader = c.getClassLoader();
            return classLoader == null || Objects.equals(classLoader, ClassLoader.getPlatformClassLoader());
        }
    }

    /** Resolves the classes of serialized values with the loader of the persistence unit, under a filter. */
    private static final class UnitObjectInputStream extends ObjectInputStream {
        private final ClassLoader loader;

        UnitObjectInputStream(InputStream in, ClassLoader loader, ObjectInputFilter filter) throws IOException {
            super(in);
            this.loader = loader;
            setObjectInputFilter(filter);
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass description) throws IOException, ClassNotFoundException {
            try {
                return Class.forName(description.getName(), false, loader);
            } catch (ClassNotFoundException _) {
                return super.resolveClass(description);
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private static Object nullable(ResultSet results, Object value, boolean primitive) throws SQLException {
        return primitive || !results.wasNull() ? value : null;
    }

    private static Class<?> boxed(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        return switch (type.getName()) {
            case "int" -> Integer.class;
            case "long" -> Long.class;
            case "short" -> Short.class;
            case "byte" -> Byte.class;
            case "char" -> Character.class;
            case "boolean" -> Boolean.class;
            case "float" -> Float.class;
            default -> Double.class;
        };
    }

    private static byte[] unboxed(Byte[] values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = values[i];
        }
        return result;
    }

    private static Byte[] boxed(byte[] values) {
        if (values == null) {
            return null; // NOSONAR java:S1168 - a SQL NULL stays null, it is not an empty array
        }
        Byte[] result = new Byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = values[i];
        }
        return result;
    }

    private static String unboxed(Character[] values) {
        StringBuilder result = new StringBuilder(values.length);
        for (Character value : values) {
            result.append(value.charValue());
        }
        return result.toString();
    }
}
