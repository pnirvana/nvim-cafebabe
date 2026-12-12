package shop;

import java.util.List;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.Singular;
import lombok.ToString;
import lombok.With;

@Getter
@ToString
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder(toBuilder = true)
public class Product {
    private final long id;
    @With private final String title;
    @Builder.Default private int cents = 100;
    @Setter private boolean available;
    @Singular private final List<String> tags;
}
