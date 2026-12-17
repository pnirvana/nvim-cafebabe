package g.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import g.core.Greeter;
import org.junit.jupiter.api.Test;

class AppTest {
    @Test
    void greets() {
        assertTrue(new Greeter().greet("bob").contains("Bob"));
    }

    @Test
    void readsResource() {
        assertTrue(getClass().getResource("/app.properties") != null);
    }
}
