package shop;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class Beans {
    @Value("${shop.mail.host}") private String host;
    @Value("${shop.banner:hello}") private String banner;

    @Bean
    public Clock clock() { return Clock.systemUTC(); }
}
