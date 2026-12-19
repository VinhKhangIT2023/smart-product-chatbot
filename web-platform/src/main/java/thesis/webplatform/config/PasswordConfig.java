package thesis.webplatform.config;

import java.time.Clock;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;

@Configuration(proxyBeanMethods=false)
public class PasswordConfig {
    @Bean Clock clock() { return Clock.systemUTC(); }
    @Bean public PasswordEncoder passwordEncoder() {
        String version="pbkdf2@SpringSecurity_v5_8";
        return new DelegatingPasswordEncoder(version, Map.of(version,Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8()));
    }
}
