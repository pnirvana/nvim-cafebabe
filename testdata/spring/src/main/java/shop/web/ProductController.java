package shop.web;

import java.time.Clock;
import java.util.Collection;

import lombok.AllArgsConstructor;
import lombok.val;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import shop.Catalog;
import shop.Product;

@RestController
@RequestMapping(ProductController.BASE)
@AllArgsConstructor
public class ProductController {
    static final String BASE = "/api/products";

    private final Catalog catalog;
    private final Clock clock;

    @GetMapping
    public Collection<Product> all() { return catalog.all(); }

    @GetMapping("/{id}")
    public Product one(@PathVariable long id) { return catalog.find(id).orElseThrow(); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Product add(@RequestBody NewProduct body) {
        val product = Product.builder().id(clock.millis()).title(body.title()).tag("new").build();
        return catalog.add(product.withTitle(product.getTitle().strip()));
    }

    @RequestMapping(path = "/{id}/price", method = {RequestMethod.GET, RequestMethod.HEAD})
    public String price(@PathVariable("id") long number) { return catalog.price(one(number)).toString(); }

    @DeleteMapping(value = "/{id}")
    public void remove(@PathVariable long id) { }

    public record NewProduct(String title) { }
}
