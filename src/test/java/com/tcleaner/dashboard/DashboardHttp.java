package com.tcleaner.dashboard;

import org.springframework.security.core.userdetails.UserDetails;
import org.apache.catalina.Context;
import org.apache.catalina.Manager;
import org.apache.catalina.Session;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A fresh browser session on the application's loopback connector for each request. */
public final class DashboardHttp implements BeforeEachCallback, AfterEachCallback {
    private static final Pattern CSRF = Pattern.compile("<meta name=\"_csrf\" content=\"([^\"]+)\"");
    private final List<Session> sessions = new ArrayList<>();
    private HttpClient client;
    private Manager manager;
    private String origin;
    private ExtensionContext context;
    private DashboardHttp controllers;

    @Override
    public void beforeEach(ExtensionContext context) {
        var app = (ServletWebServerApplicationContext) SpringExtension.getApplicationContext(context);
        this.context = context;
        connect((TomcatWebServer) app.getWebServer());
    }

    /** Controller contract, never used for authorization tests. */
    public DashboardHttp controllers() {
        if (controllers == null) {
            controllers = new DashboardHttp();
            controllers.connect(DashboardControllerServer.forClass(context));
        }
        return controllers;
    }

    private void connect(TomcatWebServer server) {
        origin = "http://127.0.0.1:" + server.getPort();
        manager = ((Context) server.getTomcat().getHost().findChild("")).getManager();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public void afterEach(ExtensionContext context) {
        try {
            sessions.stream().filter(Session::isValid).forEach(Session::expire);
        } finally {
            if (client != null) client.close();
            if (controllers != null) controllers.afterEach(context);
        }
    }

    private RestTestClient.Builder<?> browser() {
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(15));
        return RestTestClient.bindToServer(factory).baseUrl(origin);
    }

    public void assertLocation(String expected, String actual) {
        assertEquals(URI.create(origin + expected), URI.create(origin).resolve(actual));
    }

    public RestTestClient anonymous() {
        return browser().build();
    }

    public RestTestClient as(UserDetails principal) {
        return browserFor(session(principal)).build();
    }

    public RestTestClient as(UserDetails principal, String extraCookie) {
        return browser().defaultHeader(HttpHeaders.COOKIE,
                "JSESSIONID=" + session(principal).getId() + "; " + extraCookie).build();
    }

    private RestTestClient.Builder<?> browserFor(Session session) {
        return browser().defaultHeader(HttpHeaders.COOKIE, "JSESSIONID=" + session.getId());
    }

    private Session session(UserDetails principal) {
        var session = manager.createSession(null);
        sessions.add(session);
        authenticate(session, principal);
        return session;
    }

    private static void authenticate(Session session, UserDetails principal) {
        var token = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        session.getSession().setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(token));
    }

    public RestTestClient withCsrf(UserDetails principal) {
        // A stale session can retain a valid CSRF token after its owner's role changes.
        var session = session(DashboardTestUsers.admin());
        var page = browserFor(session).build().get().uri("/dashboard/overview").exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        var token = CSRF.matcher(page);
        assertTrue(token.find(), "Missing CSRF token on the overview page");
        if (principal == null) {
            session.getSession().removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        } else {
            authenticate(session, principal);
        }
        return browserFor(session).defaultHeader("X-CSRF-TOKEN", token.group(1)).build();
    }
}
