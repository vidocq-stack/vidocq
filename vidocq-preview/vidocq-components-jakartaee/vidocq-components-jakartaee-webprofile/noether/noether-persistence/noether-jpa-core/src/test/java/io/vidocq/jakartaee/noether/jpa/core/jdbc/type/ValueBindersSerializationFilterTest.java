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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.vidocq.jakartaee.noether.jpa.core.jdbc.type.fixtures.SubPackageValue;
import io.vidocq.jakartaee.noether.jpa.core.jdbc.type.fixtures.SubPackageValueTwin;
import io.vidocq.jakartaee.noether.jpa.core.model.AccessKind;
import io.vidocq.jakartaee.noether.jpa.core.model.BasicAttribute;
import io.vidocq.jakartaee.noether.jpa.core.model.ColumnModel;
import io.vidocq.jakartaee.noether.jpa.core.model.ValueConversion;
import io.vidocq.jakartaee.noether.jpa.core.model.build.fixtures.Money;
import io.vidocq.jakartaee.noether.jpa.dialect.Dialect;
import io.vidocq.jakartaee.noether.jpa.dialect.StandardDialect;
import jakarta.persistence.FetchType;
import jakarta.persistence.PersistenceException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/**
 * Serialized values are read back from database bytes, which are untrusted input: deserialization must be protected
 * by a JEP 290 ObjectInputFilter. Legitimate values (the declared type, the JDK value types and the collections that
 * do not hash on read) still round-trip; other classes, the hash-based collections unless named, over-deep graphs and
 * over-sized arrays are rejected with a PersistenceException.
 */
class ValueBindersSerializationFilterTest {

    private static final Dialect ANSI = new StandardDialect() {
        @Override
        public String name() {
            return "ansi";
        }
    };

    private static final String HASH_BASED = "java.util.HashMap,java.util.HashSet,java.util.LinkedHashMap,"
        + "java.util.LinkedHashSet,java.util.CollSer,java.util.ImmutableCollections";

    private final ValueBinders binders = new ValueBinders(getClass().getClassLoader());

    private static BasicAttribute attribute(Class<?> type) {
        return new BasicAttribute("v", type, AccessKind.FIELD, Object.class, ColumnModel.defaultFor("v"),
            !type.isPrimitive(), FetchType.EAGER, false, new ValueConversion.None(), false);
    }

    private static byte[] serialize(Object value) throws IOException {
        return serialize(value, _ -> false, null);
    }

    /**
     * Serializes {@code value}, writing {@code replacement} wherever a placeholder is: a set can then hold a graph
     * whose hashing would make building it as slow as reading it.
     */
    private static byte[] serialize(Object value, Predicate<Object> placeholder, Object replacement)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ReplacingOutputStream(bytes, placeholder, replacement)) {
            out.writeObject(value);
        }
        return bytes.toByteArray();
    }

    private static final class ReplacingOutputStream extends ObjectOutputStream {
        private final Predicate<Object> placeholder;
        private final Object replacement;

        ReplacingOutputStream(ByteArrayOutputStream out, Predicate<Object> placeholder, Object replacement)
                throws IOException {
            super(out);
            this.placeholder = placeholder;
            this.replacement = replacement;
            enableReplaceObject(replacement != null);
        }

        @Override
        protected Object replaceObject(Object object) {
            return placeholder.test(object) ? replacement : object;
        }
    }

    /** Binders whose allow property holds {@code value}, as at the start of a unit. */
    private ValueBinders bindersAllowing(String value) {
        return new ValueBinders(getClass().getClassLoader(), ValueBinders.GeneratedCode.NONE, value);
    }

    private Object readRaw(Class<?> declaredType, byte[] bytes) throws SQLException {
        return readRaw(binders, declaredType, bytes);
    }

    /** Reads raw column bytes through the binder of the declared type, as a database read would. */
    private static Object readRaw(ValueBinders binders, Class<?> declaredType, byte[] bytes) throws SQLException {
        ValueBinder binder = binders.of(attribute(declaredType));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:filter" + System.nanoTime());
                Statement statement = connection.createStatement()) {
            statement.execute("create table t (v blob)");
            try (PreparedStatement insert = connection.prepareStatement("insert into t values (?)")) {
                insert.setBytes(1, bytes);
                insert.executeUpdate();
            }
            try (ResultSet results = statement.executeQuery("select v from t")) {
                assertThat(results.next()).isTrue();
                return binder.read(results, 1);
            }
        }
    }

    private Object roundTrip(Class<?> type, Object value) throws SQLException {
        return roundTrip(binders, type, value);
    }

    private static Object roundTrip(ValueBinders binders, Class<?> type, Object value) throws SQLException {
        ValueBinder binder = binders.of(attribute(type));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:rt" + System.nanoTime());
                Statement statement = connection.createStatement()) {
            statement.execute("create table t (v blob)");
            try (PreparedStatement insert = connection.prepareStatement("insert into t values (?)")) {
                binder.bind(ANSI, insert, 1, value);
                insert.executeUpdate();
            }
            try (ResultSet results = statement.executeQuery("select v from t")) {
                assertThat(results.next()).isTrue();
                return binder.read(results, 1);
            }
        }
    }

    /** The read fails with a PersistenceException whose cause is the refusal of the filter. */
    private static AbstractThrowableAssert<?, ? extends Throwable> assertRefused(ThrowingCallable read) {
        return assertThatThrownBy(read)
            .isInstanceOf(PersistenceException.class)
            .hasMessageContaining("deserialize")
            .hasCauseInstanceOf(InvalidClassException.class);
    }

    @Test
    void aValueOfTheDeclaredTypeStillRoundTrips() throws SQLException {
        assertThat(roundTrip(Money.class, new Money(1999))).isEqualTo(new Money(1999));
    }

    @Test
    void aJdkObjectGraphIsAccepted() throws SQLException {
        List<Object> graph = new ArrayList<>(List.of("text", 42, new TreeMap<>(Map.of("k", "v"))));
        assertThat(roundTrip(ArrayList.class, graph)).isEqualTo(graph);
    }

    /** A serializable class outside the allowlist: not JDK, not the declared type, not its package. */
    static class EvilPayload implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    @Test
    void aPayloadWithAClassOutsideTheAllowlistIsRejected() throws Exception {
        byte[] payload = serialize(new EvilPayload());

        assertRefused(() -> readRaw(Money.class, payload));
    }

    @Test
    void anOverDeepObjectGraphIsRejected() throws Exception {
        Object deep = "leaf";
        for (int i = 0; i < 100; i++) {
            deep = new ArrayList<>(List.of(deep));
        }
        byte[] payload = serialize(deep);

        assertRefused(() -> readRaw(ArrayList.class, payload));
    }

    @Test
    void anOverSizedArrayIsRejected() throws Exception {
        byte[] payload = serialize(new byte[2_000_000]);

        assertRefused(() -> readRaw(Money.class, payload));
    }

    /** The collections that hash their elements as they are read need the allow property, even as the declared type. */
    @Test
    void theHashBasedCollectionsAreRefusedByDefault() throws Exception {
        List<Object> values = List.of(new HashMap<>(Map.of("k", 1)), new HashSet<>(Set.of(1)),
            new LinkedHashMap<>(Map.of("k", 1)), new LinkedHashSet<>(Set.of(1)), Set.of(1), Map.of("k", 1), List.of(1));

        for (Object value : values) {
            byte[] payload = serialize(value);
            assertRefused(() -> readRaw(Serializable.class, payload));
        }
        byte[] map = serialize(new HashMap<>(Map.of("k", 1)));
        assertRefused(() -> readRaw(HashMap.class, map));
    }

    @Test
    void theHashBasedCollectionsRoundTripOnceNamed() throws SQLException {
        ValueBinders allowing = bindersAllowing(HASH_BASED);
        List<Object> values = List.of(new HashMap<>(Map.of("k", 1)), new HashSet<>(Set.of(1)),
            new LinkedHashMap<>(Map.of("k", 1)), new LinkedHashSet<>(List.of(1, 2)), Set.of(1, 2, 3),
            Map.of("k", 1), List.of(1, 2, 3));

        for (Object value : values) {
            assertThat(roundTrip(allowing, Serializable.class, value)).as(value.getClass().getName()).isEqualTo(value);
        }
    }

    /**
     * A {@code java.net.URL} inside a {@code HashMap}, the map being allowed: reading the map hashes the key, and
     * hashing a URL resolves its host. The URL here has no host, so building and serializing the payload makes no
     * network lookup.
     */
    @Test
    void aUrlInsideAnAllowedHashMapIsRejected() throws Exception {
        HashMap<Object, Object> map = new HashMap<>();
        map.put(URI.create("file:///noether").toURL(), "value");
        byte[] payload = serialize(map);

        assertRefused(() -> readRaw(bindersAllowing("java.util.HashMap"), HashMap.class, payload));
    }

    /**
     * Sets nested 40 levels deep, each holding the next two: hashing the root on read walks 2^40 sets. The read must
     * be refused at once, not after the hashing.
     */
    @Test
    void aNestedHashSetBombIsRefusedQuickly() throws Exception {
        byte[] payload = serialize(hashSetBomb(40));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertRefused(() -> readRaw(HashSet.class, payload)));
    }

    private static Set<Object> hashSetBomb(int depth) {
        Set<Object> root = new HashSet<>();
        Set<Object> left = root;
        Set<Object> right = new HashSet<>();
        for (int i = 0; i < depth; i++) {
            Set<Object> nextLeft = new HashSet<>();
            Set<Object> nextRight = new HashSet<>();
            nextLeft.add("leaf");
            left.add(nextLeft);
            left.add(nextRight);
            right.add(nextLeft);
            right.add(nextRight);
            left = nextLeft;
            right = nextRight;
        }
        return root;
    }

    /**
     * Each of 16 levels holds 4 distinct sets that each hold every set of the level below: hashing the root costs
     * 4^16 set hashes, within the depth and reference limits (16 levels, a few hundred references).
     */
    @Test
    void aWideHashSetBombIsRefusedQuickly() throws Exception {
        byte[] payload = serialize(wideHashSetBomb(4, 16));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertRefused(() -> readRaw(HashSet.class, payload)));
    }

    /**
     * Built from the top down, so that each set is added to its parents while it holds only its distinct marker:
     * building costs nothing, only reading hashes the whole graph.
     */
    private static Set<Object> wideHashSetBomb(int width, int depth) {
        Set<Object> root = new HashSet<>();
        List<Set<Object>> parents = List.of(root);
        for (int d = 0; d < depth; d++) {
            List<Set<Object>> level = new ArrayList<>();
            for (int i = 0; i < width; i++) {
                Set<Object> set = new HashSet<>();
                set.add(d * 1000 + i);
                level.add(set);
            }
            for (Set<Object> parent : parents) {
                parent.addAll(level);
            }
            parents = level;
        }
        return root;
    }

    /**
     * Lists of 1,000 references to the next list, 18 deep: reading them is cheap, hashing the top one visits 1000^18
     * lists. One HashSet holding the top list hashes it on read.
     */
    @Test
    void aChainOfSharedListsInAHashSetIsRefusedQuickly() throws Exception {
        Object placeholder = new EvilPayload();
        byte[] payload = serialize(new HashSet<>(Set.of(placeholder)), placeholder::equals,
            sharedListChain(1000, 18));

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertRefused(() -> readRaw(HashSet.class, payload)));
    }

    /** Nothing hashes the same chain when no hash-based collection holds it: it reads at once. */
    @Test
    void aChainOfSharedListsAloneIsReadQuickly() throws Exception {
        byte[] payload = serialize(sharedListChain(1000, 18));

        Object read = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> readRaw(ArrayList.class, payload));
        assertThat(read).isInstanceOf(ArrayList.class);
    }

    private static List<Object> sharedListChain(int copies, int levels) {
        Object next = "leaf";
        for (int d = 0; d < levels; d++) {
            next = new ArrayList<>(Collections.nCopies(copies, next));
        }
        @SuppressWarnings("unchecked")
        List<Object> top = (List<Object>) next;
        return top;
    }

    /**
     * 30 sets, 3 per level on 10 levels, each holding every set of the next level, under a root set that holds the
     * top set 49,000 times through back-references: within 32 hash-based collections, the root hashes the top set
     * 49,000 times.
     */
    @Test
    void aSharedSetGraphIsRefusedQuickly() throws Exception {
        List<Set<Object>> level = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            level.add(new HashSet<>(Set.of(i)));
        }
        for (int d = 1; d < 10; d++) {
            List<Set<Object>> up = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                Set<Object> set = new HashSet<>();
                set.add(-1 - i - d * 1000);
                set.addAll(level);
                up.add(set);
            }
            level = up;
        }
        Set<Object> top = level.getFirst();
        Set<Object> root = new LinkedHashSet<>();
        root.add(top);
        for (int i = 0; i < 49_000; i++) {
            root.add(new EvilPayload());
        }
        byte[] payload = serialize(root, EvilPayload.class::isInstance, top);

        assertTimeoutPreemptively(Duration.ofSeconds(5),
            () -> assertRefused(() -> readRaw(LinkedHashSet.class, payload)));
    }

    @Test
    void thirtyTwoNamedHashBasedCollectionsAreRead() throws Exception {
        ArrayList<Set<Integer>> sets = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            sets.add(new HashSet<>(Set.of(i)));
        }

        assertThat(roundTrip(bindersAllowing("java.util.HashSet"), ArrayList.class, sets)).isEqualTo(sets);
    }

    @Test
    void aThirtyThirdNamedHashBasedCollectionIsRefused() throws Exception {
        ArrayList<Set<Integer>> sets = new ArrayList<>();
        for (int i = 0; i < 33; i++) {
            sets.add(new HashSet<>(Set.of(i)));
        }
        byte[] payload = serialize(sets);
        ValueBinders allowing = bindersAllowing("java.util.HashSet");

        assertRefused(() -> readRaw(allowing, ArrayList.class, payload)).rootCause().hasMessageContaining("at most 32");
    }

    @Test
    void aSerializableAttributeRejectsAnApplicationClassOutsideTheAllowlist() throws Exception {
        byte[] payload = serialize(new EvilPayload());

        assertRefused(() -> readRaw(Serializable.class, payload));
    }

    @Test
    void aSerializableAttributeRejectsAJdkClassOutsideTheAllowlist() throws Exception {
        byte[] payload = serialize(new File("noether"));

        assertRefused(() -> readRaw(Serializable.class, payload));
    }

    /** The JDK value types Noether reads back, whatever the declared type of the attribute. */
    @Test
    void theJdkValueTypesRoundTripThroughASerializableAttribute() throws SQLException {
        List<Serializable> values = new ArrayList<>(List.of("text", 42, 42L, (short) 4, (byte) 2, 1.5d, 2.5f, 'c', true,
            new BigDecimal("12.34"), new BigInteger("123456789012345678901234567890"),
            LocalDate.of(2026, 12, 14), LocalDateTime.of(2026, 12, 14, 10, 30), Instant.ofEpochSecond(1_700_000_000L),
            ZonedDateTime.of(2026, 12, 14, 10, 30, 0, 0, ZoneId.of("Europe/Paris")), Duration.ofMinutes(5),
            DayOfWeek.MONDAY, UUID.fromString("5b1d1a3e-8d7c-4f6b-9a2e-0c1d2e3f4a5b"), Locale.CANADA_FRENCH,
            new byte[] {1, 2}, new ArrayList<>(List.of("a", "b")), new TreeMap<>(Map.of("k", 1)),
            new TreeSet<>(Set.of(1, 2)), new CopyOnWriteArrayList<>(List.of(1, 2)),
            (Serializable) Collections.emptyList(), (Serializable) Collections.singletonList("one"),
            (Serializable) Collections.unmodifiableList(new ArrayList<>(List.of("x"))),
            (Serializable) Collections.unmodifiableMap(new TreeMap<>(Map.of("k", "v")))));
        values.addAll(legacyJdkValues());

        for (Serializable value : values) {
            Object read = roundTrip(Serializable.class, value);
            if (value instanceof byte[] bytes) {
                assertThat(read).isEqualTo(bytes);
            } else {
                assertThat(read).as(value.getClass().getName()).isEqualTo(value);
            }
        }
    }

    /** The legacy date and collection types: applications still store them, so they are what the test reads back. */
    @SuppressWarnings({"JavaUtilDate", "JdkObsolete"})
    private static List<Serializable> legacyJdkValues() {
        GregorianCalendar calendar = new GregorianCalendar(TimeZone.getTimeZone("Europe/Paris"), Locale.FRANCE);
        calendar.setTimeInMillis(1_700_000_000_000L);
        return List.of(new Date(1_700_000_000_000L), new java.sql.Timestamp(1_700_000_000_000L), calendar,
            new LinkedList<>(List.of(1)), new Vector<>(List.of(1, 2)));
    }

    @Test
    void anArrayDequeRoundTrips() throws SQLException {
        Object read = roundTrip(Serializable.class, new ArrayDeque<>(List.of(1, 2)));

        assertThat(read).isInstanceOf(ArrayDeque.class);
        List<Object> elements = new ArrayList<>((ArrayDeque<?>) read);
        assertThat(elements).containsExactly(1, 2);
    }

    @Test
    void sortedCollectionsWithTheJdkComparatorsRoundTrip() throws SQLException {
        TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(List.of("b", "A"));
        TreeMap<Integer, String> reversed = new TreeMap<>(Collections.reverseOrder());
        reversed.putAll(Map.of(1, "one", 2, "two"));

        TreeSet<?> readNames = (TreeSet<?>) roundTrip(Serializable.class, names);
        TreeMap<?, ?> readReversed = (TreeMap<?, ?>) roundTrip(Serializable.class, reversed);

        List<Object> nameOrder = new ArrayList<>(readNames);
        List<Object> keyOrder = new ArrayList<>(readReversed.keySet());
        assertThat(nameOrder).containsExactly("A", "b");
        assertThat(readNames.comparator()).isSameAs(String.CASE_INSENSITIVE_ORDER);
        assertThat(keyOrder).containsExactly(2, 1);
    }

    @Test
    void aCollectionOfTheDeclaredTypePackageStillRoundTrips() throws SQLException {
        Holder holder = new Holder(new ArrayList<>(List.of(new Item("a"), new Item("b"))),
            new TreeMap<>(Map.of("k", new Item("c"))));

        assertThat(roundTrip(Holder.class, holder)).isEqualTo(holder);
    }

    @Test
    void aClassOfTheExactPackageOfTheDeclaredTypeIsAccepted() throws SQLException {
        Wrapper wrapper = new Wrapper(new Item("same package"));

        assertThat(roundTrip(Wrapper.class, wrapper)).isEqualTo(wrapper);
    }

    @Test
    void aClassOfASubPackageOfTheDeclaredTypeIsRefused() throws Exception {
        byte[] payload = serialize(new Wrapper(new SubPackageValue("sub-package")));

        assertRefused(() -> readRaw(Wrapper.class, payload));
    }

    @Test
    void theAllowPropertyNamesAClassOnANameBoundary() throws Exception {
        ValueBinders allowing = bindersAllowing(SubPackageValue.class.getName());
        byte[] named = serialize(new Wrapper(new SubPackageValue("named")));
        byte[] twin = serialize(new Wrapper(new SubPackageValueTwin("twin")));

        assertThat(readRaw(allowing, Wrapper.class, named)).isEqualTo(new Wrapper(new SubPackageValue("named")));
        assertRefused(() -> readRaw(allowing, Wrapper.class, twin));
    }

    @Test
    void theAllowPropertyNamesAPackageAndItsSubPackages() throws Exception {
        ValueBinders allowing = bindersAllowing("io.vidocq.jakartaee.noether.jpa.core.jdbc.");
        byte[] payload = serialize(new Wrapper(new SubPackageValue("allowed")));

        assertThat(readRaw(allowing, Wrapper.class, payload)).isEqualTo(new Wrapper(new SubPackageValue("allowed")));
    }

    @Test
    void theAllowPropertyRefusesARootOfTheJdk() {
        assertAllowPropertyRefused("com.acme., java.", "java.");
        assertAllowPropertyRefused("com.sun", "com.sun");
    }

    @Test
    void theAllowPropertyRefusesAPackageOfTheJdk() {
        assertAllowPropertyRefused("java.util", "java.util");
        assertAllowPropertyRefused("java.util.HashMap.", "java.util.HashMap.");
    }

    @Test
    void theAllowPropertyNamesAJdkClass() throws SQLException {
        URI uri = URI.create("https://example.org/noether");

        assertThat(roundTrip(bindersAllowing("java.net.URI"), Serializable.class, uri)).isEqualTo(uri);
    }

    @Test
    void theAllowPropertyRefusesAJdkClassThatDoesNotExist() {
        assertAllowPropertyRefused("java.util.NoSuchCollection", "java.util.NoSuchCollection");
    }

    @Test
    void theAllowPropertyRefusesASingleSegment() {
        assertAllowPropertyRefused("com", "'com'");
        assertAllowPropertyRefused("org.", "'org.'");
    }

    @Test
    void theAllowPropertyRefusesAnEmptySegment() {
        assertAllowPropertyRefused("com.acme..", "com.acme..");
        assertAllowPropertyRefused("com..acme", "com..acme");
        assertAllowPropertyRefused(".com.acme", ".com.acme");
    }

    @Test
    void theAllowPropertyRefusesAnEmptyEntry() {
        assertAllowPropertyRefused("com.acme.,,com.other.", "empty");
    }

    private void assertAllowPropertyRefused(String property, String named) {
        assertThatThrownBy(() -> bindersAllowing(property))
            .isInstanceOf(PersistenceException.class)
            .hasMessageContaining(ValueBinders.SERIALIZATION_ALLOW)
            .hasMessageContaining(named);
    }

    /** An application value type of the declared type's package, holding standard collections. */
    record Holder(ArrayList<Item> items, Map<String, Item> byKey) implements Serializable {
    }

    record Item(String name) implements Serializable {
    }

    /** An application value type holding a value of any serializable class. */
    record Wrapper(Serializable value) implements Serializable {
    }
}
