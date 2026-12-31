package guard;

import static org.springframework.http.HttpMethod.POST;

import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@SpringBootApplication
public class Guard {
  public static void main(String[] args) {
    SpringApplication.run(Guard.class, args);
  }

  @Bean
  InMemoryUserDetailsManager users() {
    var users = new InMemoryUserDetailsManager();
    var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    for (String role : new String[] {"ADMIN", "DBA_REVIEWER", "DEVELOPER"}) {
      String name = role.split("_")[0].toLowerCase(java.util.Locale.ROOT);
      String password = System.getenv().getOrDefault("GUARD_" + role, name + "-demo");
      users.createUser(
          User.withUsername(name).password(encoder.encode(password)).roles(role).build());
    }
    return users;
  }

  @Bean
  SecurityFilterChain security(HttpSecurity http) throws Exception {
    return http.authorizeHttpRequests(
            a ->
                a.requestMatchers(POST, "/api/reviews")
                    .hasAnyRole("ADMIN", "DEVELOPER")
                    .requestMatchers(POST, "/api/reviews/{id}/{action}")
                    .hasAnyRole("ADMIN", "DBA_REVIEWER")
                    .requestMatchers(POST, "/api/**")
                    .denyAll()
                    .anyRequest()
                    .authenticated())
        .headers(h -> h.contentSecurityPolicy(c -> c.policyDirectives(
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; object-src 'none'; base-uri 'none'; "
                + "form-action 'self'; frame-ancestors 'none'")))
        .formLogin(f -> f.defaultSuccessUrl("/", true))
        .build();
  }
}
