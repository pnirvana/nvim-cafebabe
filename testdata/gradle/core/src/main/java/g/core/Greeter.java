package g.core;

import g.core.gen.Version;
import org.apache.commons.lang3.StringUtils;

public class Greeter {
    public String greet(String name) {
        return System.getProperty("greeting", "Hi") + ", " + StringUtils.capitalize(name) + " (" + Version.NUMBER + ")";
    }
}
