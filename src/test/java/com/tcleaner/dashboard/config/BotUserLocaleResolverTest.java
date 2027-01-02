package com.tcleaner.dashboard.config;

import com.tcleaner.dashboard.DashboardHttpTest;
import com.tcleaner.dashboard.DashboardTestUsers;
import com.tcleaner.dashboard.repository.BotUserRepository;
import com.tcleaner.dashboard.service.ingestion.BotUserUpserter;
import jakarta.persistence.EntityManagerFactory;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Session;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DashboardHttpTest
class BotUserLocaleResolverTest {
    private static final Locale DEFAULT = Locale.forLanguageTag("ru");
    @Autowired BotUserUpserter upserter;
    @Autowired BotUserRepository users;
    @Autowired EntityManagerFactory entityManagerFactory;
    private final long userId = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
    private TomcatWebServer server;
    private HttpClient client;

    @BeforeEach
    void startServer() {
        var resolver = new BotUserLocaleResolver(upserter, DEFAULT);
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getLoopbackAddress());
        server = (TomcatWebServer) factory.getWebServer(context -> {
            var servlet = context.addServlet("locale", new HttpServlet() {
                @Override protected void doGet(HttpServletRequest request, HttpServletResponse response)
                        throws IOException {
                    if ("set".equals(request.getParameter("operation"))) {
                        resolver.setLocale(request, response, Locale.ENGLISH);
                        response.getWriter().write(Boolean.toString(
                                SecurityContextHolder.getContext().getAuthentication() == null));
                    } else {
                        response.getWriter().write(resolver.resolveLocale(request).toLanguageTag());
                    }
                }
            });
            servlet.addMapping("/");
            context.addFilter("securityContext", new SecurityContextHolderFilter(
                    new HttpSessionSecurityContextRepository()))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/*");
        });
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void cleanUp() {
        client.close();
        server.stop();
        server.destroy();
        users.deleteById(userId);
    }

    private Authentication user() {
        var principal = DashboardTestUsers.user("alice", userId);
        return UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
    }

    private String request(Authentication auth, String language, String query) throws Exception {
        Session session = null;
        if (auth != null) {
            var context = (org.apache.catalina.Context) server.getTomcat().getHost().findChild("");
            session = context.getManager().createSession(null);
            var security = SecurityContextHolder.createEmptyContext();
            security.setAuthentication(auth);
            session.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security);
        }
        try {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/" + query)).GET();
            if (language != null) builder.header("Accept-Language", language);
            if (session != null) builder.header("Cookie", "JSESSIONID=" + session.getId());
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            return response.body();
        } finally {
            if (session != null && session.isValid()) session.expire();
        }
    }

    private String resolve(Authentication auth, String language) throws Exception {
        return request(auth, language, "");
    }

    @Test void userWithStoredLanguage() throws Exception {
        upserter.setLanguage(userId, "fa");
        assertThat(resolve(user(), "en")).isEqualTo("fa");
    }
    @Test void userWithPtBrStored() throws Exception {
        upserter.setLanguage(userId, "pt-BR");
        assertThat(resolve(user(), "en")).isEqualTo("pt-BR");
    }
    @Test void acceptLanguageWithRegionNormalizedToBotLanguage() throws Exception {
        assertThat(resolve(user(), "ru-RU")).isEqualTo("ru");
    }
    @Test void acceptLanguageGermanRegionNormalized() throws Exception {
        assertThat(resolve(user(), "de-DE")).isEqualTo("de");
    }
    @Test void acceptLanguageUnknownFallsToDefault() throws Exception {
        assertThat(resolve(user(), "xx-YY")).isEqualTo("ru");
    }
    @Test void userWithoutStoredLanguageFallsBackToHeader() throws Exception {
        assertThat(resolve(user(), "en")).isEqualTo("en");
    }
    @Test void userWithInvalidStoredCode() throws Exception {
        upserter.setLanguage(userId, "xx");
        assertThat(resolve(user(), "de")).isEqualTo("de");
    }
    @Test void adminFallsBackToHeader() throws Exception {
        var admin = DashboardTestUsers.admin();
        assertHeaderWithoutDatabase(UsernamePasswordAuthenticationToken.authenticated(admin, null, admin.getAuthorities()));
    }
    @Test void anonymousNoHeaderFallsToDefault() throws Exception {
        var anonymous = new AnonymousAuthenticationToken("key", "anon",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        assertThat(resolve(anonymous, null)).isNotNull();
    }
    @Test void unexpectedPrincipalType() throws Exception {
        assertHeaderWithoutDatabase(UsernamePasswordAuthenticationToken.authenticated("just-a-string", null, List.of()));
    }
    private void assertHeaderWithoutDatabase(Authentication auth) throws Exception {
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            long before = stats.getPrepareStatementCount();
            assertThat(resolve(auth, "en")).isEqualTo("en");
            assertThat(stats.getPrepareStatementCount()).isEqualTo(before);
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }
    @Test void setLocaleNoop() throws Exception {
        assertThat(request(null, null, "?operation=set")).isEqualTo("true");
    }
    @Test void missingLocaleFromRequestWrapperFallsBackToConfiguredDefault() {
        assertThat(BotUserLocaleResolver.headerOrDefault(null, DEFAULT)).isEqualTo(DEFAULT);
    }
}
