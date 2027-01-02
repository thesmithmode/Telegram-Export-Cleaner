package com.tcleaner.dashboard.auth.telegram;

import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.assertThat;

abstract class TelegramLoginFixture {
    static boolean deletesCookie(String header) {
        return java.util.Arrays.stream(header.split("; *")).skip(1).anyMatch(attribute ->
                attribute.equalsIgnoreCase("Max-Age=0")
                        || attribute.equalsIgnoreCase("Expires=Thu, 01 Jan 1970 00:00:10 GMT"));
    }

    private static final String PASSWORD = "temporary-test-password";
    private static final java.nio.file.Path KEYSTORE = createKeystore();

    private static java.nio.file.Path createKeystore() {
        try {
            var path = java.nio.file.Files.createTempFile("dashboard-tls-", ".p12");
            java.nio.file.Files.delete(path);
            path.toFile().deleteOnExit();
            var keytool = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool");
            var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "dashboard",
                    "-keyalg", "RSA", "-storetype", "PKCS12", "-keystore", path.toString(),
                    "-storepass", PASSWORD, "-keypass", PASSWORD, "-dname", "CN=localhost",
                    "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-validity", "2", "-noprompt")
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (process.waitFor() != 0) throw new IllegalStateException("keytool failed: " + output);
            return path;
        } catch (Exception e) {
            throw new IllegalStateException("Could not create HTTPS test certificate", e);
        }
    }

    @org.springframework.test.context.DynamicPropertySource
    static void sslProperties(org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("server.ssl.enabled", () -> true);
        properties.add("server.ssl.key-store", () -> KEYSTORE.toUri().toString());
        properties.add("server.ssl.key-store-password", () -> PASSWORD);
        properties.add("server.ssl.key-store-type", () -> "PKCS12");
        properties.add("dashboard.auth.bootstrap.enabled", () -> false);
    }
    private static java.net.http.HttpClient newClient() {
        try {
            var store = java.security.KeyStore.getInstance("PKCS12");
            try (var input = java.nio.file.Files.newInputStream(KEYSTORE)) { store.load(input, PASSWORD.toCharArray()); }
            var trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var ssl = javax.net.ssl.SSLContext.getInstance("TLS");
            ssl.init(null, trust.getTrustManagers(), null);
            return java.net.http.HttpClient.newBuilder().sslContext(ssl).build();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port;
    @Autowired org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext application;
    final java.util.Set<org.apache.catalina.Session> sessions = new java.util.HashSet<>();
    final java.net.http.HttpClient client = newClient();

    java.net.http.HttpResponse<String> post(String data, String cookie) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                "https://127.0.0.1:" + port + "/dashboard/login/telegram"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("initData="
                        + java.net.URLEncoder.encode(data, java.nio.charset.StandardCharsets.UTF_8)));
        if (cookie != null) request.header("Cookie", cookie);
        return client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    org.apache.catalina.Manager manager() {
        var server = (org.springframework.boot.tomcat.TomcatWebServer) application.getWebServer();
        return ((org.apache.catalina.Context) server.getTomcat().getHost().findChild("")).getManager();
    }

    org.apache.catalina.Session session(java.net.http.HttpResponse<String> response) throws Exception {
        String cookie = response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        String id = cookie.substring("JSESSIONID=".length()).split(";", 2)[0];
        var session = manager().findSession(id);
        assertThat(session).isNotNull();
        sessions.add(session);
        return session;
    }

    String cookie(org.apache.catalina.Session session) { return "JSESSIONID=" + session.getId(); }

    java.net.http.HttpResponse<String> get(String path, org.apache.catalina.Session session) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + port + path)).GET();
        if (session != null) request.header("Cookie", cookie(session));
        return client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    java.net.http.HttpResponse<String> form(String path, String body, String cookie, String csrf) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
        if (cookie != null) request.header("Cookie", cookie);
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        return client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    static String encode(String data) {
        return java.net.URLEncoder.encode(data, java.nio.charset.StandardCharsets.UTF_8);
    }
}
