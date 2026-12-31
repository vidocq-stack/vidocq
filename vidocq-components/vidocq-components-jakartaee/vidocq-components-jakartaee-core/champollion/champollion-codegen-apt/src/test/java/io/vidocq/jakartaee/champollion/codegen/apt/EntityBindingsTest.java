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
package io.vidocq.jakartaee.champollion.codegen.apt;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The entities a JAX-RS resource returns or accepts get a generated binding like any other class, so their package
 * needs no {@code opens} for JSON-B (Vidocq/vidocq#684): the Jakarta Persistence annotations change nothing for
 * JSON-B, and the shapes entities take, associations that point back, an embedded class, a mapped superclass, the
 * legacy date types and a {@code transient} field, are written and read as the runtime writes and reads them.
 */
class EntityBindingsTest {

    /** The Jakarta Persistence annotations an entity carries, as sources: Champollion does not depend on the API. */
    private static final String[] JPA = {"Entity", "Id", "GeneratedValue", "Column", "Table", "OneToMany",
        "ManyToOne", "ManyToMany", "Version", "Transient", "Embeddable", "Embedded", "MappedSuperclass", "Lob",
        "Enumerated", "ElementCollection", "JoinColumn", "Temporal"};

    private static GeneratedBindings shop;

    @BeforeAll
    static void compileTheEntities(@TempDir Path tmp) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        for (String annotation : JPA) {
            sources.put("jakarta.persistence." + annotation, "package jakarta.persistence;\n"
                    + "import java.lang.annotation.*;\n"
                    + "@Retention(RetentionPolicy.RUNTIME) public @interface " + annotation
                    + " { String mappedBy() default \"\"; String name() default \"\"; }\n");
        }
        sources.put("shop.Resource", """
                package shop;
                import jakarta.ws.rs.*;
                import java.util.List;
                @Path("/shop")
                public class Resource {
                    @GET public List<Book> books() { return null; }
                    @POST public Person person(Person p) { return p; }
                    @GET @Path("opening") public Opening opening() { return null; }
                    @GET @Path("note") public Note note() { return null; }
                    @GET @Path("guarded") public Guarded guarded() { return null; }
                    @GET @Path("tree") public Tree tree() { return null; }
                    @GET @Path("hidden") public Hidden hidden() { return null; }
                }
                """);
        sources.put("shop.Base", """
                package shop;
                import jakarta.persistence.*;
                @MappedSuperclass
                public abstract class Base {
                    @Id @GeneratedValue private Long id;
                    @Version private int version;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public int getVersion() { return version; }
                    public void setVersion(int version) { this.version = version; }
                }
                """);
        sources.put("shop.Book", """
                package shop;
                import jakarta.persistence.*;
                import java.util.*;
                @Entity @Table(name = "books")
                public class Book extends Base {
                    @Column private String title;
                    @ManyToOne @JoinColumn private Person author;
                    @OneToMany(mappedBy = "book") private List<Loan> loans = new ArrayList<>();
                    @Enumerated private Kind kind;
                    @Embedded private Address address;
                    @Transient private String cache;
                    public Book() { }
                    public String getTitle() { return title; }
                    public void setTitle(String title) { this.title = title; }
                    public Person getAuthor() { return author; }
                    public void setAuthor(Person author) { this.author = author; }
                    public List<Loan> getLoans() { return loans; }
                    public void setLoans(List<Loan> loans) { this.loans = loans; }
                    public Kind getKind() { return kind; }
                    public void setKind(Kind kind) { this.kind = kind; }
                    public Address getAddress() { return address; }
                    public void setAddress(Address address) { this.address = address; }
                    public String getCache() { return cache; }
                    public void setCache(String cache) { this.cache = cache; }
                }
                """);
        sources.put("shop.Kind", "package shop; public enum Kind { NOVEL, ESSAY }\n");
        sources.put("shop.Address", """
                package shop;
                @jakarta.persistence.Embeddable
                public class Address { public String street; public String city; }
                """);
        sources.put("shop.Person", """
                package shop;
                import jakarta.persistence.*;
                import java.util.*;
                @Entity
                public class Person extends Base {
                    private String name;
                    @ManyToMany private Set<Book> books = new HashSet<>();
                    @ElementCollection private Set<String> tags;
                    @Lob private byte[] photo;
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public Set<Book> getBooks() { return books; }
                    public void setBooks(Set<Book> books) { this.books = books; }
                    public Set<String> getTags() { return tags; }
                    public void setTags(Set<String> tags) { this.tags = tags; }
                    public byte[] getPhoto() { return photo; }
                    public void setPhoto(byte[] photo) { this.photo = photo; }
                }
                """);
        sources.put("shop.Loan", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Loan extends Base {
                    @ManyToOne private Book book;
                    private java.time.LocalDate since;
                    public Book getBook() { return book; }
                    public void setBook(Book book) { this.book = book; }
                    public java.time.LocalDate getSince() { return since; }
                    public void setSince(java.time.LocalDate since) { this.since = since; }
                }
                """);
        sources.put("shop.Opening", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Opening {
                    @Id public Long id;
                    @Temporal public java.util.Date opened;
                    public java.util.Calendar closed;
                    public java.util.GregorianCalendar checked;
                    @jakarta.json.bind.annotation.JsonbDateFormat("yyyy-MM-dd") public java.util.Date day;
                    public java.util.List<java.util.Date> holidays;
                    public Opening() { }
                }
                """);
        sources.put("shop.Note", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Note {
                    @Id protected Long id;
                    protected String text;
                    protected Note() { }
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getText() { return text; }
                    public void setText(String text) { this.text = text; }
                }
                """);
        sources.put("shop.Guarded", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Guarded {
                    @Id private Long id;
                    private String name;
                    private transient String cached;
                    public transient String scratch;
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                    public String getCached() { return cached; }
                    public void setCached(String cached) { this.cached = cached; }
                }
                """);
        sources.put("shop.Tree", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Tree {
                    @Id public Long id;
                    @ManyToOne public Tree parent;
                    @OneToMany public java.util.List<Tree> children;
                }
                """);
        sources.put("shop.Hidden", """
                package shop;
                import jakarta.persistence.*;
                @Entity
                public class Hidden {
                    @Id private Long id;
                    private Hidden() { }
                    public Long getId() { return id; }
                    public void setId(Long id) { this.id = id; }
                }
                """);
        shop = GeneratedBindings.compile(tmp, sources);
    }

    @AfterAll
    static void close() throws Exception {
        shop.close();
    }

    @Test
    void anEntityWithItsAssociationsAndItsSuperclassGetsABinding() {
        for (String type : new String[] {"Book", "Person", "Loan", "Address"}) {
            assertTrue(shop.hasBinding("shop." + type), type + ": " + shop.notes());
        }
        assertFalse(shop.hasBinding("shop.Base"), "a mapped superclass is bound through its subclasses");
    }

    @Test
    void anEntityThatHoldsItselfGetsABinding() {
        assertTrue(shop.hasBinding("shop.Tree"), shop.notes()::toString);
    }

    @Test
    void aCycleOfObjectsIsRefusedWithAJsonbExceptionLikeTheRuntimeRefusesIt() throws Exception {
        Object tree = shop.newInstance("shop.Tree");
        tree.getClass().getField("parent").set(tree, tree);
        Jsonb reflective = shop.runtime();
        JsonbException runtime = assertThrows(JsonbException.class, () -> reflective.toJson(tree));
        try (Jsonb jsonb = shop.jsonbWithBindings()) {
            JsonbException generated = assertThrows(JsonbException.class, () -> jsonb.toJson(tree));
            assertEquals(runtime.getMessage(), generated.getMessage());
        }
    }

    @Test
    void anEntityWithAProtectedConstructorGetsABinding() throws Exception {
        assertTrue(shop.hasBinding("shop.Note"), shop.notes()::toString);
        var constructor = shop.type("shop.Note").getDeclaredConstructor();
        constructor.setAccessible(true);
        Object note = constructor.newInstance();
        note.getClass().getMethod("setText", String.class).invoke(note, "kept");
        assertEquals(shop.writeRuntime("shop.Note", note), shop.writeStatic("shop.Note", note));
    }

    @Test
    void anEntityWithAPrivateConstructorKeepsTheRuntimeAndSaysWhy() {
        assertFalse(shop.hasBinding("shop.Hidden"));
        assertTrue(shop.noted("shop.Hidden", "no accessible no-argument constructor"), shop.notes()::toString);
    }

    @Test
    @SuppressWarnings("JavaUtilDate") // the legacy date types are what this test binds
    void theLegacyDateTypesGetABindingAndAreMappedAsTheRuntimeMapsThem() throws Exception {
        assertTrue(shop.hasBinding("shop.Opening"), shop.notes()::toString);
        Object opening = shop.newInstance("shop.Opening");
        Class<?> type = opening.getClass();
        type.getField("id").set(opening, 7L);
        type.getField("opened").set(opening, new java.util.Date(1_700_000_000_123L));
        type.getField("closed").set(opening, java.util.GregorianCalendar.from(
                java.time.ZonedDateTime.parse("2026-03-04T10:15:30+01:00[Europe/Paris]")));
        type.getField("checked").set(opening, java.util.GregorianCalendar.from(
                java.time.ZonedDateTime.parse("2026-03-04T00:00:00Z[UTC]")));
        type.getField("day").set(opening, new java.util.Date(1_700_000_000_000L));
        type.getField("holidays").set(opening, java.util.List.of(new java.util.Date(0L), new java.util.Date(86_400_000L)));
        String expected = shop.writeRuntime("shop.Opening", opening);
        assertEquals(expected, shop.writeStatic("shop.Opening", opening));
        assertEquals(describe(shop.readRuntime("shop.Opening", expected)),
                describe(shop.readStatic("shop.Opening", expected)));
    }

    @Test
    void aTransientFieldHidesItsPropertyAsTheRuntimeHidesIt() throws Exception {
        assertTrue(shop.hasBinding("shop.Guarded"), shop.notes()::toString);
        Object guarded = shop.newInstance("shop.Guarded");
        Class<?> type = guarded.getClass();
        type.getMethod("setName", String.class).invoke(guarded, "n");
        type.getMethod("setCached", String.class).invoke(guarded, "c");
        type.getField("scratch").set(guarded, "s");
        String written = shop.writeRuntime("shop.Guarded", guarded);
        assertEquals(written, shop.writeStatic("shop.Guarded", guarded));
        assertFalse(written.contains("cached") || written.contains("scratch"), written);
        String json = "{\"name\":\"x\",\"cached\":\"y\",\"scratch\":\"z\"}";
        Object read = shop.readStatic("shop.Guarded", json);
        assertNull(type.getMethod("getCached").invoke(read));
        assertNull(type.getField("scratch").get(read));
        assertEquals("x", type.getMethod("getName").invoke(read));
    }

    @Test
    void anAssociationIsWrittenAsTheRuntimeWritesIt() throws Exception {
        Object author = shop.newInstance("shop.Person");
        author.getClass().getMethod("setName", String.class).invoke(author, "Hugo");
        author.getClass().getMethod("setTags", java.util.Set.class).invoke(author, new java.util.LinkedHashSet<>(
                java.util.List.of("a", "b")));
        author.getClass().getMethod("setPhoto", byte[].class).invoke(author, (Object) new byte[] {1, 2, 3});
        author.getClass().getMethod("setId", Long.class).invoke(author, 3L);
        Object book = shop.newInstance("shop.Book");
        book.getClass().getMethod("setTitle", String.class).invoke(book, "Les Miserables");
        book.getClass().getMethod("setAuthor", author.getClass()).invoke(book, author);
        book.getClass().getMethod("setKind", shop.type("shop.Kind")).invoke(book, shop.enumConstant("shop.Kind", "NOVEL"));
        Object address = shop.newInstance("shop.Address");
        address.getClass().getField("city").set(address, "Paris");
        book.getClass().getMethod("setAddress", address.getClass()).invoke(book, address);
        assertEquals(shop.writeRuntime("shop.Book", book), shop.writeStatic("shop.Book", book));
        String json = shop.writeRuntime("shop.Book", book);
        assertEquals(describe(shop.readRuntime("shop.Book", json)), describe(shop.readStatic("shop.Book", json)));
    }

    /** The properties of {@code value} as the runtime writes them, to compare two values of one class. */
    private static String describe(Object value) throws Exception {
        return shop.runtime().toJson(value);
    }
}
