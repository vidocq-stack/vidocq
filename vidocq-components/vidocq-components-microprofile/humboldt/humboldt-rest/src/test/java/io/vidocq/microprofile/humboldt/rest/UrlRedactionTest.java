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
package io.vidocq.microprofile.humboldt.rest;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.vidocq.microprofile.humboldt.propagator.w3c.W3CPropagators;
import io.vidocq.microprofile.humboldt.sdk.trace.SdkTracerProvider;
import io.vidocq.microprofile.humboldt.sdk.trace.SimpleSpanProcessor;
import io.vidocq.microprofile.humboldt.sdk.trace.export.InMemorySpanExporter;
import io.vidocq.microprofile.humboldt.sdk.trace.samplers.Sampler;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;

import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.clientRequest;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.clientResponse;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerRequest;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.containerResponse;
import static io.vidocq.microprofile.humboldt.rest.JaxRsFakes.uriInfo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What a span records of a URL: no user information, no fragment, and no value of a query parameter that usually
 * holds a credential.
 */
class UrlRedactionTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider provider;

    @BeforeEach
    void setUp() {
        exporter = InMemorySpanExporter.create();
        provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        GlobalOpenTelemetry.resetForTest();
        GlobalOpenTelemetry.set(new OpenTelemetry() {
            @Override public TracerProvider getTracerProvider() { return provider; }
            @Override public ContextPropagators getPropagators() { return W3CPropagators.get(); }
            @Override public MeterProvider getMeterProvider() { return MeterProvider.noop(); }
        });
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(UrlRedaction.KEYS_PROPERTY);
        GlobalOpenTelemetry.resetForTest();
        provider.close();
    }

    @Test
    void the_query_of_a_server_request_has_the_values_of_credential_parameters_replaced() {
        assertEquals("page=2&access_token=REDACTED&code=REDACTED&sort=name",
                serverQuery("page=2&access_token=s3cr3t&code=abc123&sort=name"));
        assertEquals("Signature=REDACTED&AWSAccessKeyId=REDACTED&X-Goog-Signature=REDACTED&sig=REDACTED",
                serverQuery("Signature=a%2Bb&AWSAccessKeyId=AKIA&X-Goog-Signature=zz&sig=1"));
        assertEquals("API_KEY=REDACTED&Password=REDACTED", serverQuery("API_KEY=k&Password=p"));
    }

    @Test
    void a_parameter_name_is_compared_after_percent_decoding() {
        assertEquals("access%5Ftoken=REDACTED&to%6Ben=REDACTED", serverQuery("access%5Ftoken=a&to%6Ben=b"));
    }

    @Test
    void the_rest_of_the_query_is_kept_as_it_is() {
        assertEquals("a=1&b&=c&d=&e=x=y", serverQuery("a=1&b&=c&d=&e=x=y"));
        assertEquals("q=caf%C3%A9&n=1", serverQuery("q=caf%C3%A9&n=1"));
        assertEquals("token", serverQuery("token"), "a name without a value has nothing to hide");
    }

    @Test
    void the_query_of_an_outgoing_call_is_redacted_too() {
        assertEquals("https://api.example.com/p?q=1&api_key=REDACTED",
                clientUrl("https://api.example.com/p?q=1&api_key=s3cr3t"));
        assertEquals("https://api.example.com/p?X-Amz-Signature=REDACTED",
                clientUrl("https://api.example.com/p?X-Amz-Signature=abcdef#frag"));
    }

    @Test
    void a_parameter_listed_in_the_configuration_is_redacted_as_well() {
        System.setProperty(UrlRedaction.KEYS_PROPERTY, "session, Ticket");

        assertEquals("a=1&session=REDACTED&ticket=REDACTED&token=REDACTED",
                serverQuery("a=1&session=x&ticket=y&token=z"));
        assertEquals("http://h/p?session=REDACTED", clientUrl("http://h/p?session=x"));
    }

    @Test
    void user_information_is_dropped_whatever_the_authority_looks_like() {
        assertEquals("https://api.example.com/p?q=1", clientUrl("https://user:secret@api.example.com/p?q=1"));
        // A host name with an underscore is no server-based authority for java.net.URI: no host, no user info.
        URI registry = URI.create("http://user:secret@my_service:8080/p?q=1");
        assertNull(registry.getHost());
        assertNull(registry.getUserInfo());
        assertEquals("http://my_service:8080/p?q=1", clientUrl("http://user:secret@my_service:8080/p?q=1"));
        assertEquals("http://host/p", clientUrl("http://a@b@host/p"));
    }

    @Test
    void an_url_with_nothing_to_hide_is_recorded_as_it_is() {
        for (String url : List.of("http://api.example.com:8081/orders?x=1", "https://h/a%20b/c?d=%26", "http://h",
                "http://h/?", "//h:80/c", "/relative?x=1")) {
            assertEquals(url, clientUrl(url));
        }
    }

    private String serverQuery(String rawQuery) {
        ContainerRequestContext req = containerRequest("GET", uriInfo(URI.create("http://localhost/"), "hello",
                URI.create("http://localhost/hello?" + rawQuery)));
        new HumboldtServerRequestFilter().filter(req);
        new HumboldtServerResponseFilter().filter(req, containerResponse(200));
        return exporter.getFinishedSpans().getLast().attributes().get(HumboldtServerRequestFilter.URL_QUERY);
    }

    private String clientUrl(String url) {
        ClientRequestContext req = clientRequest("GET", URI.create(url),
                new jakarta.ws.rs.core.MultivaluedHashMap<>(), new HashMap<>());
        new HumboldtClientRequestFilter().filter(req);
        new HumboldtClientResponseFilter().filter(req, clientResponse(200));
        return exporter.getFinishedSpans().getLast().attributes().get(HumboldtClientRequestFilter.URL_FULL);
    }
}
