package shop;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param maxItems most items in one order */
@ConfigurationProperties("shop.limits")
public record Limits(int maxItems, double maxTotal) {
}
