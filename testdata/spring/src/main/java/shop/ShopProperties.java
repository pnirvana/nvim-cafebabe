package shop;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "shop")
public class ShopProperties {
    public enum Mode { LIVE, TEST_ONLY }

    /** Name shown to customers. */
    private String displayName = "Shop";
    private Mode mode = Mode.LIVE;
    private Duration timeout = Duration.ofSeconds(5);
    private boolean discounts;
    private List<String> currencies = List.of("EUR");
    private Map<String, String> labels = Map.of();
    private final Mail mail = new Mail();

    @Data
    public static class Mail {
        private String host = "localhost";
        private int port = 25;
    }
}
