package io.vidocq.jakartaee.noether.jpa.cdi.moduleit;

import jakarta.inject.Qualifier;
import java.lang.annotation.*;

/**
 * Keeps the {@code orders} data source out of {@code @Default}, and is the qualifier the {@code orders} unit names in
 * {@code persistence.xml}: the unit and the pool carry one name, as a Quarkus or a server application often does.
 */
@Qualifier
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.FIELD, ElementType.PARAMETER, ElementType.TYPE})
public @interface Orders {
}
