package com.tcleaner.dashboard;

import org.junit.jupiter.api.extension.RegisterExtension;
import com.tcleaner.dashboard.DashboardHttp;
import com.tcleaner.dashboard.DashboardHttpTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@DashboardHttpTest
class DashboardMobileLayoutTest {
    @RegisterExtension final DashboardHttp http = new DashboardHttp();

    @Test
    void renderedOwnerTablesFitPhonesAndKeepAllActions(@TempDir Path pages) throws Exception {
        for (String page : List.of("events", "users", "chats", "subscriptions", "overview", "user/42")) {
            var response = http.as(DashboardTestUsers.admin()).get().uri("/dashboard/" + page)
                    .header("Accept-Language", Locale.forLanguageTag("ru").toLanguageTag())
                    .exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
            Files.write(pages.resolve(page.replace('/', '-') + ".html"), response);
        }
        var log = pages.resolve("layout.log");
        var process = new ProcessBuilder("node", "src/test/resources/dashboard/mobile-layout.cjs", pages.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(40, TimeUnit.SECONDS)).as("layout runner timed out").isTrue();
            assertThat(process.exitValue()).as("Chrome layout checks%n%s", Files.readString(log)).isZero();
        } finally {
            process.destroyForcibly();
        }
    }
}
