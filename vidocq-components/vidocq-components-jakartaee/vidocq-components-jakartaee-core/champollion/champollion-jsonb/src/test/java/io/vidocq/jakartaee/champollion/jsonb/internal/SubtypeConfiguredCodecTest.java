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
package io.vidocq.jakartaee.champollion.jsonb.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import jakarta.json.bind.JsonbConfig;
import jakarta.json.bind.adapter.JsonbAdapter;
import jakarta.json.bind.annotation.JsonbSubtype;
import jakarta.json.bind.annotation.JsonbTypeInfo;
import jakarta.json.bind.serializer.DeserializationContext;
import jakarta.json.bind.serializer.JsonbDeserializer;
import jakarta.json.stream.JsonParser;
import java.lang.reflect.Type;
import org.junit.jupiter.api.Test;

/**
 * An adapter or a deserializer that the configuration registers for a concrete class below a
 * {@code @JsonbTypeInfo} reads that class when it is read through its parent, as it does when the class is read as
 * itself (the write side already does).
 */
class SubtypeConfiguredCodecTest {

    @JsonbTypeInfo(key = "kind", value = {
            @JsonbSubtype(alias = "cat", type = Cat.class),
            @JsonbSubtype(alias = "dog", type = Dog.class)})
    public interface Animal {}

    public static class Cat implements Animal {
        public String name;
        public boolean admin;
    }

    public static class Dog implements Animal {
        public String name;
        public boolean admin;
    }

    public static class Holder {
        public Animal pet;
    }

    public static class CatForm {
        public String label;
    }

    public static class CatFromForm implements JsonbAdapter<Cat, CatForm> {
        @Override
        public CatForm adaptToJson(Cat cat) {
            CatForm form = new CatForm();
            form.label = cat.name;
            return form;
        }

        @Override
        public Cat adaptFromJson(CatForm form) {
            Cat cat = new Cat();
            cat.name = "adapted:" + form.label;
            return cat;
        }
    }

    public static class DogDeserializer implements JsonbDeserializer<Dog> {
        @Override
        public Dog deserialize(JsonParser parser, DeserializationContext ctx, Type rtType) {
            String label = null;
            while (parser.hasNext()) {
                JsonParser.Event event = parser.next();
                if (event == JsonParser.Event.KEY_NAME && "label".equals(parser.getString())) {
                    parser.next();
                    label = parser.getString();
                } else if (event == JsonParser.Event.END_OBJECT) {
                    break;
                }
            }
            Dog dog = new Dog();
            dog.name = "deserialized:" + label;
            return dog;
        }
    }

    @Test
    void aConfiguredAdapterReadsItsSubtypeThroughTheParent() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new CatFromForm()))) {
            Cat direct = jsonb.fromJson("{\"label\":\"tom\",\"name\":\"n\",\"admin\":true}", Cat.class);
            assertEquals("adapted:tom", direct.name);
            assertEquals(false, direct.admin);
            Animal viaParent = jsonb.fromJson("{\"kind\":\"cat\",\"label\":\"tom\",\"name\":\"n\",\"admin\":true}",
                    Animal.class);
            Cat cat = (Cat) viaParent;
            assertEquals("adapted:tom", cat.name);
            assertEquals(false, cat.admin);
            Holder holder = jsonb.fromJson("{\"pet\":{\"kind\":\"cat\",\"label\":\"tom\",\"admin\":true}}", Holder.class);
            assertEquals("adapted:tom", ((Cat) holder.pet).name);
            assertEquals(false, ((Cat) holder.pet).admin);
        }
    }

    @Test
    void aConfiguredDeserializerReadsItsSubtypeThroughTheParent() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withDeserializers(new DogDeserializer()))) {
            Dog direct = jsonb.fromJson("{\"label\":\"rex\",\"admin\":true}", Dog.class);
            assertEquals("deserialized:rex", direct.name);
            assertEquals(false, direct.admin);
            Dog viaParent = (Dog) jsonb.fromJson("{\"kind\":\"dog\",\"label\":\"rex\",\"admin\":true}", Animal.class);
            assertEquals("deserialized:rex", viaParent.name);
            assertEquals(false, viaParent.admin);
            Holder holder = jsonb.fromJson("{\"pet\":{\"kind\":\"dog\",\"label\":\"rex\",\"admin\":true}}", Holder.class);
            assertEquals("deserialized:rex", ((Dog) holder.pet).name);
            assertEquals(false, ((Dog) holder.pet).admin);
        }
    }

    @Test
    void aSubtypeWithoutConfiguredCodecIsStillReadByItsMembers() throws Exception {
        try (Jsonb jsonb = JsonbBuilder.create(new JsonbConfig().withAdapters(new CatFromForm())
                .withDeserializers(new DogDeserializer()))) {
            Holder holder = jsonb.fromJson("{\"pet\":{\"kind\":\"cat\",\"label\":\"tom\"}}", Holder.class);
            assertEquals("adapted:tom", ((Cat) holder.pet).name);
        }
        try (Jsonb jsonb = JsonbBuilder.create()) {
            Cat cat = (Cat) jsonb.fromJson("{\"kind\":\"cat\",\"name\":\"n\",\"admin\":true}", Animal.class);
            assertEquals("n", cat.name);
            assertEquals(true, cat.admin);
        }
    }
}
