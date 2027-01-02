package com.tcleaner.dashboard;

import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;

import java.net.InetSocketAddress;
import java.util.EnumSet;

/**
 * Servlet-level contracts for user-scoped reporting, behind the owner-only application gate.
 * Uses the application's MVC beans and repositories, with a separate loopback-only servlet
 * context. No changes to the actual application connector or to a principal's authorities.
 */
final class DashboardControllerServer implements AutoCloseable {
    private final TomcatWebServer server;

    private DashboardControllerServer(WebApplicationContext application) {
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(new InetSocketAddress("127.0.0.1", 0).getAddress());
        server = (TomcatWebServer) factory.getWebServer(context -> {
            var dispatcher = new DispatcherServlet();
            dispatcher.setApplicationContext(application);
            var servlet = context.addServlet("dashboard", dispatcher);
            servlet.setLoadOnStartup(1);
            servlet.addMapping("/");
            var security = new SecurityContextHolderFilter(new HttpSessionSecurityContextRepository());
            var csrf = new CsrfFilter(new HttpSessionCsrfTokenRepository());
            var requests = EnumSet.of(DispatcherType.REQUEST);
            context.addFilter("session", security).addMappingForUrlPatterns(requests, true, "/*");
            context.addFilter("csrf", csrf).addMappingForUrlPatterns(requests, true, "/*");
        });
        server.start();
    }

    static TomcatWebServer forClass(ExtensionContext context) {
        var app = (WebApplicationContext) SpringExtension.getApplicationContext(context);
        var store = context.getParent().orElseThrow().getStore(
                ExtensionContext.Namespace.create(DashboardControllerServer.class));
        return store.computeIfAbsent(app, key -> new DashboardControllerServer(app),
                DashboardControllerServer.class).server;
    }

    @Override
    public void close() {
        server.stop();
        server.destroy();
    }
}
