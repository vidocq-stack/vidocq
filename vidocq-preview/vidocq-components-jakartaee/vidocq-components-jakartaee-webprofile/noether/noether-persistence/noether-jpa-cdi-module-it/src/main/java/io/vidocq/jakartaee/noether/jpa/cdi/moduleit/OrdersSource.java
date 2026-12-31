package io.vidocq.jakartaee.noether.jpa.cdi.moduleit;

import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.transaction.TransactionManager;
import javax.sql.DataSource;

/**
 * A data source bean named {@code orders}, as a pool of the Vidocq runtime is: the name of the persistence unit
 * {@code orders} too (Vidocq/vidocq#1293).
 */
@Dependent
public class OrdersSource {
    public static final String URL = "jdbc:h2:mem:moduleit-orders;DB_CLOSE_DELAY=-1";

    @Produces @Singleton @Named("orders") @Orders public DataSource ordersSource(TransactionManager manager) {
        return new EnlistingDataSource(URL, manager);
    }
}
