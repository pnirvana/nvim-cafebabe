package shop.app;

import shop.Item;
import shop.StandardPriceService;

public class Main {
    public static void main(String[] args) {
        Checkout checkout = new Checkout(new StandardPriceService());
        checkout.add(Item.builder().name("coffee").cents(450).build());
        checkout.add(Item.builder().name("tea").cents(300).discounted(true).build());
        int total = checkout.total();
        System.out.println("Total: " + total);
    }
}
