package com.tcleaner.dashboard.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@DisplayName("Dashboard frontend assets")
class DashboardFrontendAssetsTest {

    private static final Path STATIC_DASHBOARD = Path.of("src/main/resources/static/dashboard");
    private static final Path USERS_JS = STATIC_DASHBOARD.resolve("js/pages/users.js");
    private static final Pattern CONFLICT_MARKER = Pattern.compile("(?m)^(<<<<<<<|=======|>>>>>>>)");
    private static final int PROCESS_TIMEOUT_SECONDS = 30;
    private static final Set<String> IGNORED_REPOSITORY_DIRECTORIES = Set.of(
            ".git", "target", ".venv", ".uv-cache", ".pytest_cache", "__pycache__", "node_modules");

    @Test
    void chartJsIsBundledAsAPinnedWebJar() throws IOException {
        var chart = new org.springframework.core.io.ClassPathResource(
                "META-INF/resources/webjars/chart.js/4.4.1/dist/chart.umd.js");
        assertThat(chart.exists()).isTrue();
        assertThat(chart.contentLength()).isGreaterThan(10_000);
    }

    @Test
    @DisplayName("репозиторий не содержит Git conflict markers в текстовых файлах")
    void sourceFilesDoNotContainConflictMarkers() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("."))) {
            List<Path> offenders = files
                    .filter(Files::isRegularFile)
                    .filter(DashboardFrontendAssetsTest::isRepositoryFile)
                    .filter(DashboardFrontendAssetsTest::isTextSourceFile)
                    .filter(path -> {
                        try {
                            return CONFLICT_MARKER.matcher(Files.readString(path, StandardCharsets.UTF_8)).find();
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .toList();

            assertThat(offenders).isEmpty();
        }
    }

    @Test
    @DisplayName("dashboard JavaScript парсится Node.js")
    void dashboardJavaScriptHasValidSyntax() throws Exception {
        assumeNodeAvailable();

        try (Stream<Path> files = Files.walk(STATIC_DASHBOARD.resolve("js"))) {
            for (Path jsFile : files.filter(path -> path.toString().endsWith(".js")).toList()) {
                ProcessResult result = run("node", "--check", jsFile.toString());
                assertThat(result.exitCode())
                        .as("node --check %s%nstdout:%n%s%nstderr:%n%s", jsFile, result.stdout(), result.stderr())
                        .isZero();
            }
        }
    }

    @Test
    void failedEventFiltersDoNotDisplayObsoleteExports() throws Exception {
        assumeNodeAvailable();
        var result = run("node", "src/test/resources/dashboard/events-recovery.cjs");
        assertThat(result.exitCode()).as("event log: %s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    void userStatsRenderAndRecoverIndependently() throws Exception {
        assumeNodeAvailable();
        var result = run("node", "src/test/resources/dashboard/user-detail-recovery.cjs");
        assertThat(result.exitCode()).as("user stats: %s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    void subscriptionRowsShowTheSameNextPollAsTheScheduler() throws Exception {
        assumeNodeAvailable();
        var result = run("node", "src/test/resources/dashboard/subscription-next-run.cjs");
        assertThat(result.exitCode()).as("schedule display: %s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    @DisplayName("owner directory can retry a failed page without changing its filters")
    void ownerDirectoryRecoversAtTheFailedPage() throws Exception {
        assumeNodeAvailable();
        ProcessResult result = run("node", "src/test/resources/dashboard/owner-users.cjs");
        assertThat(result.exitCode()).as("node owner-users: %s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    @DisplayName("users.js содержит единственную реализацию normalizeUsername")
    void usersJsDoesNotDuplicateCriticalFunctions() throws IOException {
        String source = Files.readString(USERS_JS);

        assertThat(source.split("function normalizeUsername\\(", -1).length - 1).isEqualTo(1);
    }

    @Test
    @DisplayName("users.js загружает /dashboard/api/stats/users и рендерит пустой и заполненный список")
    void usersJsLoadsAndRendersUsers() throws Exception {
        assumeNodeAvailable();

        String usersSource = Files.readString(USERS_JS, StandardCharsets.UTF_8);
        String harness = """
                (async () => {
                const vm = require('node:vm');
                const source = %s;
                const closeDelayMatch = source.match(/const\\s+TELEGRAM_WEBAPP_CLOSE_DELAY_MS\\s*=\\s*(\\d+)\\s*;/);
                if (!closeDelayMatch) throw new Error('TELEGRAM_WEBAPP_CLOSE_DELAY_MS constant was not found');
                const closeDelay = Number(closeDelayMatch[1]);

                class Node {
                  constructor(tag, attrs = {}, children = []) {
                    this.tag = tag;
                    this.attrs = attrs || {};
                    this.children = children;
                    this.textContent = attrs?.text || '';
                    this.listeners = {};
                    this.colSpan = attrs?.colSpan;
                  }
                  appendChild(child) { this.children.push(child); return child; }
                  setAttribute(key, value) { this.attrs[key] = value; }
                  addEventListener(type, listener) { this.listeners[type] = listener; }
                  click() { this.listeners.click?.({ preventDefault: () => { this.defaultPrevented = true; } }); }
                  replaceChildren(...children) { this.children = children; }
                  queryText() { return [this.textContent, ...this.children.map(c => c.queryText ? c.queryText() : '')].join(''); }
                }

                const tbody = new Node('tbody');
                const table = new Node('table');
                const calls = [];
                const rowsQueue = [
                  [],
                  [{ botUserId: 42, username: null, displayName: 'No Username', totalExports: 2, totalMessages: 10, totalBytes: 2048, lastSeen: null }],
                  [{ botUserId: 7, username: '@Alice_User', displayName: 'Alice', totalExports: 1, totalMessages: 5, totalBytes: 512, lastSeen: null }],
                ];
                const context = {
                  console,
                  setTimeout,
                  window: {
                    location: { origin: 'https://example.test', href: '' },
                    setTimeout: (callback, delay) => { calls.push({ timeoutDelay: delay }); callback(); },
                    Dashboard: {
                      fetchJson: async (path, params) => { calls.push({ path, params }); return rowsQueue.shift(); },
                      formatNumber: value => String(value),
                      formatBytes: value => `${value} B`,
                      formatDate: value => value || '—',
                      setCountBadge: (name, value) => calls.push({ badge: name, value }),
                      initSortableTable: () => {},
                      readPeriodFromUrl: () => ({ period: 'month' }),
                      onReady: callback => callback(),
                      createElement: (tag, attrs, ...children) => new Node(tag, attrs, children),
                    },
                  },
                  document: {
                    getElementById: id => id === 'users-tbody' ? tbody : (id === 'users-table' ? table : null),
                    createElementNS: (ns, tag) => new Node(tag),
                  },
                };
                context.window.window = context.window;
                context.window.document = context.document;
                vm.createContext(context);
                vm.runInContext(source, context);
                await new Promise(resolve => setTimeout(resolve, 0));
                if (calls[0].path !== '/dashboard/api/stats/users') throw new Error(`unexpected fetch path: ${calls[0].path}`);
                if (tbody.children[0].children[0].colSpan !== 7) throw new Error('empty row colspan must match users table columns');
                if (!tbody.queryText().includes('Нет данных')) throw new Error('empty list is not rendered');
                vm.runInContext(source, context);
                await new Promise(resolve => setTimeout(resolve, 0));
                if (!tbody.queryText().includes('No Username')) throw new Error('user row is not rendered');
                if (!tbody.queryText().includes('—')) throw new Error('missing username fallback is not rendered');
                const idTelegramAction = tbody.children[0].children[2].children[0];
                if (idTelegramAction.attrs.href !== 'tg://user?id=42') throw new Error(`unexpected id href: ${idTelegramAction.attrs.href}`);
                idTelegramAction.click();
                if (context.window.location.href !== 'tg://user?id=42') throw new Error('id fallback did not use tg://user link');

                let closed = false;
                context.window.Telegram = { WebApp: {
                  openTelegramLink: (href, options) => calls.push({ openTelegramLink: href, options }),
                  close: () => { closed = true; },
                }};
                vm.runInContext(source, context);
                await new Promise(resolve => setTimeout(resolve, 0));
                const usernameTelegramAction = tbody.children[0].children[2].children[0];
                if (usernameTelegramAction.attrs.href !== 'https://t.me/Alice_User') throw new Error(`unexpected username href: ${usernameTelegramAction.attrs.href}`);
                usernameTelegramAction.click();
                const openCall = calls.find(call => call.openTelegramLink);
                if (openCall?.openTelegramLink !== 'https://t.me/Alice_User') throw new Error('Telegram WebApp did not receive https://t.me link');
                if (!calls.some(call => call.timeoutDelay === closeDelay)) throw new Error('Mini App close delay was not used');
                if (!closed) throw new Error('Mini App close was not scheduled');
                })().catch(error => { console.error(error); process.exit(1); });
                """.formatted(toJsString(usersSource));

        Path script = Files.createTempFile("users-page-test", ".cjs");
        Files.writeString(script, harness, StandardCharsets.UTF_8);
        ProcessResult result = run("node", script.toString());
        assertThat(result.exitCode())
                .as("node %s%nstdout:%n%s%nstderr:%n%s", script, result.stdout(), result.stderr())
                .isZero();
    }

    @Test
    void overviewShowsTotalsBeforeChartsFinish() throws Exception {
        ProcessResult result = run("node", "--test", "src/test/js/overview-loading.test.cjs",
                "src/test/js/dashboard-locale.test.cjs", "src/test/js/worker-status.test.cjs");
        assertThat(result.exitCode()).as("%s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    void webViewActionsKeepConfirmationAndBlockDuplicateRequests() throws Exception {
        assumeNodeAvailable();
        ProcessResult result = run("node", "--test", "src/test/js/announcements.test.cjs",
                "src/test/js/subscription-actions.test.cjs", "src/test/js/support.test.cjs");
        assertThat(result.exitCode()).as("%s %s", result.stdout(), result.stderr()).isZero();
    }

    @Test
    void starsActionsRequireConfirmationAndRecoverAfterConflict() throws Exception {
        ProcessResult result = run("node", "src/test/resources/dashboard/stars.cjs");
        assertThat(result.exitCode()).as("Stars frontend: %s", result.stderr()).isZero();
    }

    @Test
    void starsTranslationsAndSafeRenderingArePresent() throws Exception {
        var resources = Path.of("src/main/resources");
        String template = Files.readString(resources.resolve("templates/dashboard/stars.html"));
        String js = Files.readString(STATIC_DASHBOARD.resolve("js/pages/stars.js"));
        assertThat(js).doesNotContain("innerHTML", "insertAdjacentHTML", "fetch(");
        assertThat(template).contains("<dialog", "aria-labelledby", "aria-live").doesNotContain("onclick=", "style=");
        for (String suffix : List.of("", "_ru", "_de", "_es", "_pt_BR", "_ar", "_fa", "_id", "_tr", "_zh")) {
            var labels = new java.util.Properties();
            try (var reader = Files.newBufferedReader(resources.resolve("messages" + suffix + ".properties"))) {
                labels.load(reader);
            }
            var keys = Pattern.compile("#\\{(stars[.][a-zA-Z]+)\\}").matcher(template);
            while (keys.find()) {
                assertThat(labels.getProperty(keys.group(1))).as("%s %s", suffix, keys.group(1)).isNotBlank();
            }
        }
    }

    private static String toJsString(String value) {
        return "`" + value.replace("\\", "\\\\").replace("`", "\\`").replace("${", "\\${") + "`";
    }

    private static boolean isRepositoryFile(Path path) {
        for (Path segment : path.normalize()) {
            if (IGNORED_REPOSITORY_DIRECTORIES.contains(segment.toString())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTextSourceFile(Path path) {
        String file = path.getFileName().toString();
        return file.equals("Dockerfile")
                || file.equals("AGENTS.md")
                || file.endsWith(".java")
                || file.endsWith(".js")
                || file.endsWith(".html")
                || file.endsWith(".css")
                || file.endsWith(".xml")
                || file.endsWith(".properties")
                || file.endsWith(".yml")
                || file.endsWith(".yaml")
                || file.endsWith(".md")
                || file.endsWith(".txt")
                || file.endsWith(".py")
                || file.endsWith(".sql");
    }

    private static void assumeNodeAvailable() {
        try {
            ProcessResult result = run("node", "--version");
            assumeTrue(result.exitCode() == 0, "Node.js is required for dashboard JavaScript checks");
        } catch (Exception e) {
            assumeTrue(false, "Node.js is required for dashboard JavaScript checks: " + e.getMessage());
        }
    }

    private static ProcessResult run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
        CompletableFuture<String> stdout = CompletableFuture.supplyAsync(() -> readUtf8(process.getInputStream()));
        CompletableFuture<String> stderr = CompletableFuture.supplyAsync(() -> readUtf8(process.getErrorStream()));

        boolean exited = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
            return new ProcessResult(124, stdout.join(), stderr.join() + "\nProcess timed out");
        }

        return new ProcessResult(process.exitValue(), stdout.join(), stderr.join());
    }

    private static String readUtf8(InputStream input) {
        try (input) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {}
}
