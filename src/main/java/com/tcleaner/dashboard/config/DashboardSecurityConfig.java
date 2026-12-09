package com.tcleaner.dashboard.config;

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

@Configuration
public class DashboardSecurityConfig {

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain miniAppFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/dashboard/mini-app", "/dashboard/mini-app/ai-settings",
                    "/dashboard/login/telegram")
            .headers(headers -> headers
                // X-Frame-Options не поддерживает allowlist — только DENY или SAMEORIGIN.
                // Ослабляем framing только для Telegram Mini App entry/auth routes, где
                // iframe внутри web.telegram.org является частью ожидаемого login flow.
                .frameOptions(frame -> frame.disable())
                .cacheControl(Customizer.withDefaults())
                .contentSecurityPolicy(csp -> csp.policyDirectives(dashboardCsp(
                    "frame-ancestors 'self' https://web.telegram.org")))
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
    public SecurityFilterChain miniAppAiApiFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/dashboard/mini-app/api/**")
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .cacheControl(Customizer.withDefaults())
                .contentSecurityPolicy(csp -> csp.policyDirectives(dashboardCsp("frame-ancestors 'none'")))
            )
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
            // API requests use a short-lived high-entropy bearer issued after a one-use signed initData exchange.
            .csrf(csrf -> csrf.ignoringRequestMatchers("/dashboard/mini-app/api/**"));
        return http.build();
    }

    @Bean
    @Order(3)
    public SecurityFilterChain dashboardFilterChain(HttpSecurity http,
                                                     DashboardAccessDeniedHandler accessDeniedHandler) throws Exception {
        http
            .securityMatcher("/dashboard/**")
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                // no-store для HTML дашборда — см. DashboardAccessIsolationIntegrationTest#htmlPagesAreNoStore
                .cacheControl(Customizer.withDefaults())
                .contentSecurityPolicy(csp -> csp.policyDirectives(dashboardCsp("frame-ancestors 'none'")))
            )
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(
                    "/dashboard/login",
                    "/dashboard/assets/**", "/dashboard/css/**",
                    "/dashboard/js/**", "/dashboard/vendor/**",
                    "/dashboard/img/**").permitAll()
                .anyRequest().hasRole("ADMIN"))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new LoginUrlAuthenticationEntryPoint("/dashboard/login"))
                .accessDeniedHandler(accessDeniedHandler))
            .logout(logout -> logout
                .logoutUrl("/dashboard/logout")
                .logoutSuccessUrl("/dashboard/login?logout")
                .invalidateHttpSession(true)
                .deleteCookies("JSESSIONID", "tg_uid")
                .permitAll()
            );

        return http.build();
    }

    private static String dashboardCsp(String frameAncestors) {
        return "default-src 'self'; " +
            "script-src 'self' https://telegram.org; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: https://t.me; " +
            frameAncestors;
    }

}
