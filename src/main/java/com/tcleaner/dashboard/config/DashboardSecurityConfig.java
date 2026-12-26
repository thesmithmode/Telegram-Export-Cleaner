package com.tcleaner.dashboard.config;

import com.tcleaner.dashboard.auth.DashboardUserDetails;
import com.tcleaner.dashboard.domain.DashboardRole;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.tomcat.util.http.CookieProcessor;
import org.apache.tomcat.util.http.MimeHeaders;
import org.apache.tomcat.util.http.Rfc6265CookieProcessor;
import org.apache.tomcat.util.http.ServerCookies;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.TomcatContextCustomizer;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import java.nio.charset.Charset;

@Configuration
public class DashboardSecurityConfig {
    private static final String TELEGRAM_FRAME = "frame-ancestors 'self' https://web.telegram.org";

    private static boolean embedded(HttpServletRequest request) {
        return request != null && request.isSecure() && "iframe".equals(request.getHeader("Sec-Fetch-Dest"));
    }

    // Tomcat writes JSESSIONID itself, bypassing servlet response wrappers. Keep Boot's
    // cookie policy for every other request, including top-level mobile WebViews.
    @Bean
    TomcatContextCustomizer dashboardFrameCookies() {
        return context -> {
            var processor = context.getCookieProcessor();
            context.setCookieProcessor(new FrameCookies(processor == null ? new Rfc6265CookieProcessor() : processor));
        };
    }

    private record FrameCookies(CookieProcessor delegate) implements CookieProcessor {
        @Override
        public String generateHeader(Cookie cookie, HttpServletRequest request) {
            if (embedded(request) && cookie.getSecure() && "/dashboard".equals(cookie.getPath())
                    && ("JSESSIONID".equals(cookie.getName()) || "tg_uid".equals(cookie.getName()))) {
                // Cross-site iframe. Partition both cookies by top-level site, also on logout.
                cookie.setAttribute("SameSite", "None");
                cookie.setAttribute("Partitioned", "");
            }
            return delegate.generateHeader(cookie, request);
        }

        @Override
        public void parseCookieHeader(MimeHeaders headers, ServerCookies cookies) {
            delegate.parseCookieHeader(headers, cookies);
        }

        @Override
        public Charset getCharset() {
            return delegate.getCharset();
        }
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain miniAppFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/dashboard/mini-app", "/dashboard/login/telegram")
            .headers(headers -> headers
                // X-Frame-Options не поддерживает allowlist — только DENY или SAMEORIGIN.
                // На входе и после редиректа действует один список допустимых родителей.
                .frameOptions(frame -> frame.disable())
                .cacheControl(Customizer.withDefaults())
                .contentSecurityPolicy(csp -> csp.policyDirectives(dashboardCsp(TELEGRAM_FRAME)))
            )
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
            // Mini App POST приходит из iframe Telegram WebView, нет Referer/Origin,
            // CSRF token из cookie невозможен. Защита от подделки запроса —
            // HMAC-SHA256 проверка initData (TelegramMiniAppAuthVerifier):
            // подделать может только владелец bot_token. Эквивалент CSRF token.
            .csrf(csrf -> csrf
                .ignoringRequestMatchers("/dashboard/login/telegram"));

        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain retiredAiSettingsRoutes(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/dashboard/mini-app/ai-settings", "/dashboard/mini-app/api/ai/**")
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.anyRequest().denyAll())
            // Keep returning 404 even if a future version accidentally restores a handler.
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, ex) -> response.setStatus(404))
                .accessDeniedHandler((request, response, ex) -> response.setStatus(404)))
            .csrf(csrf -> csrf.ignoringRequestMatchers("/dashboard/mini-app/ai-settings",
                    "/dashboard/mini-app/api/ai/**"));
        return http.build();
    }

    @Bean
    @Order(3)
    public SecurityFilterChain dashboardFilterChain(HttpSecurity http,
                                                     DashboardAccessDeniedHandler accessDeniedHandler,
                                                     @Value("${dashboard.auth.admin.telegram-id}") long owner)
            throws Exception {
        http
            .securityMatcher("/dashboard/**")
            .headers(headers -> headers
                .frameOptions(frame -> frame.disable())
                // no-store для HTML дашборда — см. DashboardAccessIsolationIntegrationTest#htmlPagesAreNoStore
                .cacheControl(Customizer.withDefaults())
                .addHeaderWriter((request, response) -> {
                    String type = response.getContentType();
                    // Fetch metadata selects the response variant. CSP enforces the parent origin.
                    boolean inFrame = embedded(request) && type != null && type.startsWith("text/html");
                    response.setHeader("Content-Security-Policy",
                            dashboardCsp(inFrame ? TELEGRAM_FRAME : "frame-ancestors 'none'"));
                    if (!inFrame) {
                        response.setHeader("X-Frame-Options", "DENY");
                    }
                })
            )
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(
                    "/dashboard/login",
                    "/dashboard/assets/**", "/dashboard/css/**",
                    "/dashboard/js/**", "/dashboard/vendor/**",
                    "/dashboard/img/**").permitAll()
                .anyRequest().access((authentication, request) -> {
                    var authn = authentication.get();
                    return new AuthorizationDecision(authn.isAuthenticated()
                            && authn.getPrincipal() instanceof DashboardUserDetails principal
                            && principal.verifiedFor(owner)
                            && authn.getAuthorities().stream()
                                    .anyMatch(a -> DashboardRole.ADMIN.authority().equals(a.getAuthority())));
                }))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new LoginUrlAuthenticationEntryPoint("/dashboard/login"))
                .accessDeniedHandler(accessDeniedHandler))
            .logout(logout -> logout
                .logoutUrl("/dashboard/logout")
                .logoutSuccessUrl("/dashboard/login?logout")
                .invalidateHttpSession(true)
                .deleteCookies("JSESSIONID") // Also expire the previous root-scoped session cookie.
                .addLogoutHandler((request, response, authentication) -> {
                    for (String name : new String[]{"tg_uid", "JSESSIONID"}) {
                        Cookie removed = new Cookie(name, "");
                        removed.setPath("/dashboard");
                        removed.setSecure(request.isSecure());
                        removed.setHttpOnly("JSESSIONID".equals(name));
                        removed.setMaxAge(0);
                        response.addCookie(removed);
                    }
                })
                .permitAll()
            );

        return http.build();
    }

    private static String dashboardCsp(String frameAncestors) {
        return "default-src 'self'; " +
            "script-src 'self' https://telegram.org; " +
            "style-src 'self'; " +
            "img-src 'self' data: https://t.me; " +
            frameAncestors;
    }

}
