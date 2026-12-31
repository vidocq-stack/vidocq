module io.vidocq.jakartaee.noether.jpa.cdi.moduleit {
    requires io.vidocq.jakartaee.noether.jpa.cdi;
    requires io.vidocq.jakartaee.noether.jpa.core;
    requires io.vidocq.jakartaee.noether.jpa.jta;
    // The transaction manager and the JDBC XA adapter a container assembles; noether-jpa-cdi depends on neither.
    requires io.vidocq.jakartaee.mansart.transactions.core;
    requires io.vidocq.jakartaee.mansart.transactions.jdbc;
    // The transaction manager, its synchronization registry and the @TransactionScoped context of the units'
    // EntityManager beans, as mansart-transactions-cdi hands them to a container.
    requires io.vidocq.jakartaee.mansart.transactions.cdi;
    requires io.vidocq.jakartaee.vauban.core;
    requires jakarta.persistence;
    requires jakarta.transaction;
    requires jakarta.cdi;
    requires jakarta.inject;
    requires java.sql;
    exports io.vidocq.jakartaee.noether.jpa.cdi.moduleit;
    // Test entities deliberately exercise Class-File API bootstrap access, not entity reflection.
    opens io.vidocq.jakartaee.noether.jpa.cdi.moduleit to io.vidocq.jakartaee.noether.jpa.core;
    // Existing Vauban APT handles application bean creation without opening business classes to the container.
    provides io.vidocq.jakartaee.vauban.api.VaubanComponentProvider with io.vidocq.jakartaee.noether.jpa.cdi.moduleit._VaubanComponents;
    // The provider the unit xml-recorded names: the container finds it through the PersistenceProviderResolver.
    provides jakarta.persistence.spi.PersistenceProvider with io.vidocq.jakartaee.noether.jpa.cdi.moduleit.RecordingProvider;
}
