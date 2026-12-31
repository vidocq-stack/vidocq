package io.vidocq.jakartaee.foy.internal.gen;

import io.vidocq.jakartaee.foy.internal.boot.DeployOptions;
import io.vidocq.jakartaee.foy.internal.boot.Deployment;
import io.vidocq.jakartaee.foy.internal.boot.WebAppDeployer;
import io.vidocq.jakartaee.foy.internal.boot.WebAppModel;
import io.vidocq.jakartaee.foy.spi.gen.ComponentInstantiator;
import io.vidocq.jakartaee.foy.spi.gen.MethodReference;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletContextAttributeEvent;
import jakarta.servlet.ServletContextAttributeListener;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The deployed context exposes its component factory to the WebSocket module as an attribute. */
class ContextComponentInstantiatorTest {

    private Deployment deployment;

    @AfterEach
    void tearDown() {
        if (deployment != null) deployment.close();
    }

    public static class Plain {
    }

    @Test
    void aDeployedContextExposesAComponentInstantiator() throws Exception {
        var seenByInitializer = new AtomicReference<Object>();
        ServletContainerInitializer sci = (classes, c) ->
                seenByInitializer.set(c.getAttribute(ComponentInstantiator.ATTRIBUTE));
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/").initializer(sci).build(),
                DeployOptions.defaults(getClass().getClassLoader()));

        var instantiator = (ComponentInstantiator) deployment.servletContext()
                .getAttribute(ComponentInstantiator.ATTRIBUTE);

        assertNotNull(instantiator);
        assertInstanceOf(Plain.class, instantiator.newInstance(Plain.class));
        assertNotNull(seenByInitializer.get());
    }

    @Test
    void itCallsTheMethodsOfAClassWithoutACompanion() throws Throwable {
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/").build(),
                DeployOptions.defaults(getClass().getClassLoader()));
        var instantiator = (ComponentInstantiator) deployment.servletContext()
                .getAttribute(ComponentInstantiator.ATTRIBUTE);
        var hashCode = new MethodReference(Plain.class, "hashCode", MethodType.methodType(int.class), false);
        var missing = List.of(new MethodReference(Plain.class, "missing", MethodType.methodType(int.class), false));
        var plain = new Plain();

        assertEquals(plain.hashCode(), instantiator.methodCalls(Plain.class, List.of(hashCode))
                .call(0, plain, new Object[0]));
        assertThrows(ServletException.class, () -> instantiator.methodCalls(Plain.class, missing));
        ComponentInstantiator another = new ComponentInstantiator() {
            @Override
            public <T> T newInstance(Class<T> type) {
                return null;
            }
        };
        assertThrows(ServletException.class, () -> another.methodCalls(Plain.class, List.of()));
    }

    /** The attribute is the container's: it is set before the application's listeners hear attributes. */
    @Test
    void anApplicationAttributeListenerDoesNotHearTheAttribute() {
        var added = new CopyOnWriteArrayList<String>();
        ServletContextAttributeListener listener = new ServletContextAttributeListener() {
            @Override
            public void attributeAdded(ServletContextAttributeEvent event) {
                added.add(event.getName());
            }
        };
        ServletContainerInitializer sci = (classes, c) -> c.setAttribute("app.attribute", "set by the application");
        deployment = WebAppDeployer.deploy(WebAppModel.builder("/")
                        .listener(new WebAppModel.ListenerDecl(ServletContextAttributeListener.class, () -> listener))
                        .initializer(sci).build(),
                DeployOptions.defaults(getClass().getClassLoader()));

        assertNotNull(deployment.servletContext().getAttribute(ComponentInstantiator.ATTRIBUTE));
        assertEquals(List.of("app.attribute"), added);
    }
}
