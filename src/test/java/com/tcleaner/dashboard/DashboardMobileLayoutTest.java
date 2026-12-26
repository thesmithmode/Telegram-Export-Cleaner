package com.tcleaner.dashboard;

import com.tcleaner.core.TelegramExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class DashboardMobileLayoutTest {
    @Autowired MockMvc mvc;
    @MockitoBean TelegramExporter mockExporter;

    @Test
    void renderedOwnerTablesFitPhonesAndKeepAllActions(@TempDir Path pages) throws Exception {
        assumeTrue(System.getenv("CHROME_BIN") != null || Files.isExecutable(Path.of("/usr/bin/google-chrome"))
                || "true".equals(System.getenv("GITHUB_ACTIONS")), "Set CHROME_BIN to run the Chrome layout test");
        for (String page : List.of("events", "users", "chats", "subscriptions", "overview", "user/42")) {
            var response = mvc.perform(get("/dashboard/" + page).locale(Locale.forLanguageTag("ru"))
                    .with(user(DashboardTestUsers.admin()))).andExpect(status().isOk()).andReturn().getResponse();
            Files.write(pages.resolve(page.replace('/', '-') + ".html"), response.getContentAsByteArray());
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
