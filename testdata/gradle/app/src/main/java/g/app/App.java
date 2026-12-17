package g.app;

import g.core.Greeter;

public class App {
    @lombok.Value
    static class Name {
        String value;
    }

    public static void main(String[] args) {
        Name name = new Name(args.length > 0 ? args[0] : "world");
        System.out.println(new Greeter().greet(name.getValue()));
    }
}
