package shop;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;

/** Something that can be <b>sold</b>. */
@Data
@Builder
@AllArgsConstructor
@RequiredArgsConstructor
public class Item {
    private final String name;
    private final int cents;
    private boolean discounted;
}
