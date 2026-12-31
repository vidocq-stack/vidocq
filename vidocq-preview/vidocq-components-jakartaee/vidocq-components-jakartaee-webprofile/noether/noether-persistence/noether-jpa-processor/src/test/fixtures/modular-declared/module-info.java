/** An application module that declares the accesses generated for it: its entity package stays closed. */
module app {
    requires jakarta.persistence;
    requires io.vidocq.jakartaee.noether.jpa.core;

    provides io.vidocq.jakartaee.noether.jpa.core.spi.ManagedAccessProvider with app._NoetherJpaAccess;
}
