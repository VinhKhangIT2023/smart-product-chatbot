package thesis.webplatform.config;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.account.AccountNavigation;
import thesis.webplatform.account.AccountRepository;
import thesis.webplatform.account.AccountSessionFilter;
import thesis.webplatform.cart.CartLoginSuccessHandler;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, UserDetailsService users,
                                            PasswordEncoder passwords, AccountRepository accounts, CartLoginSuccessHandler cartLogin) throws Exception {
        var provider=new DaoAuthenticationProvider(users) {
            @Override protected void additionalAuthenticationChecks(UserDetails user,
                    UsernamePasswordAuthenticationToken authentication) {
                Object value=authentication.getCredentials();
                if (!(value instanceof String password) || password.codePointCount(0,password.length()) < 8
                        || password.codePointCount(0,password.length()) > 128) {
                    throw new BadCredentialsException("Không thể đăng nhập.");
                }
                super.additionalAuthenticationChecks(user,authentication);
            }
        };
        provider.setPasswordEncoder(passwords);
        http.authenticationProvider(provider);
        http.authorizeHttpRequests(auth -> auth
                // Preserve the original error status when Tomcat dispatches to Boot's error page.
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/", "/css/app.css", "/js/catalog.js", "/auth/register", "/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/products", "/products/*", "/api/products", "/api/products/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/chat", "/js/chat.js", "/api/chat/conversations/*/turns", "/api/chat/conversations/*/turns/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/chat/ui-state").permitAll()
                .requestMatchers(HttpMethod.GET, "/js/account.js").permitAll()
                .requestMatchers(HttpMethod.GET, "/js/purchase.js", "/api/purchase/ui-state").permitAll()
                .requestMatchers(HttpMethod.PUT, "/api/purchase/ui-state").permitAll()
                .requestMatchers(HttpMethod.PUT, "/api/chat/ui-state").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/admin/catalog-ui").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/admin/catalog-ui").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/chat/conversations", "/api/chat/conversations/*/turns", "/api/chat/conversations/*/restart").permitAll()
                .requestMatchers(HttpMethod.PUT, "/api/chat/conversations/*/turns/*/feedback/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/account/conversations").authenticated()
                .requestMatchers(HttpMethod.GET, "/checkout", "/js/checkout.js").authenticated()
                .requestMatchers(HttpMethod.GET, "/api/payments/readiness").authenticated()
                .requestMatchers(HttpMethod.GET, "/account/orders", "/account/orders/*", "/api/orders", "/api/orders/*", "/js/orders.js").authenticated()
                .requestMatchers(HttpMethod.GET, "/js/customer-orders.js").authenticated()
                .requestMatchers(HttpMethod.GET, "/account/orders/*/payment-result", "/api/orders/*/payment-result", "/js/payment-result.js").authenticated()
                .requestMatchers(HttpMethod.POST, "/api/orders/*/cancel", "/api/orders/*/re-add-to-cart").authenticated()
                .requestMatchers(HttpMethod.GET, "/admin/payment-exceptions", "/api/admin/payment-exceptions").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/statistics", "/api/admin/statistics", "/js/statistics.js").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/payments/vnpay/ipn", "/payments/vnpay/return").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/checkouts", "/api/checkouts/preview").authenticated()
                .requestMatchers(HttpMethod.GET, "/cart", "/api/cart", "/js/cart.js").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/cart/items").permitAll()
                .requestMatchers(HttpMethod.PATCH, "/api/cart/items/*").permitAll()
                .requestMatchers(HttpMethod.DELETE, "/api/cart/items/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/media/*", "/js/admin-media.js").permitAll()
                .requestMatchers(HttpMethod.GET, "/js/admin-products.js").permitAll()
                .requestMatchers(HttpMethod.GET, "/js/admin-operations.js", "/js/admin-users.js").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/media", "/api/admin/media/*").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/products", "/api/admin/products", "/api/admin/products/*", "/api/admin/categories").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/products/new", "/admin/products/*/edit", "/api/admin/media").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/admin/products", "/admin/products/*/edit", "/admin/products/*/disable", "/api/admin/products", "/api/admin/products/*/disable").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/admin/categories", "/admin/categories/*/archive", "/admin/products/*/archive").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/admin/categories/*/archive", "/admin/products/*/archive").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PATCH, "/api/admin/products/*").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/admin/products/*/stock", "/api/admin/products/*/stock").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/admin/categories", "/api/admin/categories").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/admin/media").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/auth/register", "/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/auth/email/resend-verification", "/auth/password/forgot", "/auth/email/verify", "/auth/password/reset").permitAll()
                .requestMatchers(HttpMethod.POST, "/auth/email/resend-verification", "/auth/password/forgot", "/auth/email/verify", "/auth/password/reset").permitAll()
                .requestMatchers(HttpMethod.GET, "/account/password").authenticated()
                .requestMatchers(HttpMethod.POST, "/auth/password/change", "/auth/logout").authenticated()
                .requestMatchers(HttpMethod.GET, "/admin", "/admin/users", "/api/admin/users").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/admin/users", "/admin/users/*/role", "/admin/users/*/lock", "/admin/users/*/unlock",
                        "/api/admin/users", "/api/admin/users/*/lock", "/api/admin/users/*/unlock").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PATCH, "/api/admin/users/*/role").hasRole("ADMIN")
                .anyRequest().denyAll());
        http.exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint((request,response,error)->{
                    if (ApiResponses.isApi(request)) ApiResponses.writeError(response,401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
                    else AccountNavigation.authenticationRequired(request,response);
                })
                .accessDeniedHandler((request,response,error)->{
                    if (ApiResponses.isApi(request)) ApiResponses.writeError(response,403,"ACCESS_DENIED","Bạn không có quyền thực hiện thao tác này.");
                    else response.sendError(403);
                }));
        http.formLogin(form -> form.loginPage("/auth/login").loginProcessingUrl("/auth/login")
                .usernameParameter("email").passwordParameter("password")
                .failureUrl("/auth/login?error")
                .successHandler(cartLogin));
        http.logout(logout -> logout.logoutUrl("/auth/logout").logoutSuccessUrl("/auth/login?logout")
                .invalidateHttpSession(true).clearAuthentication(true).deleteCookies("JSESSIONID"));
        http.sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()));
        http.addFilterBefore(new AccountSessionFilter(accounts),AuthorizationFilter.class);
        // CSRF remains enabled, including register/login/logout/password forms; no remember-me.
        return http.build();
    }
}
