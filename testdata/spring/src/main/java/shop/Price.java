package shop;

import lombok.Value;
import lombok.experimental.Accessors;

@Value
@Accessors(fluent = true)
public class Price {
    int amount;
    String currency;

    @Override public String toString() { return amount + " " + currency; }
}
