# Stage 1: Build
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml checkstyle.xml ./
COPY .mvn/maven.config .mvn/maven.config
# Dependencies in separate layer (cached on rebuild)
RUN mvn dependency:go-offline -q
COPY src/ ./src/
RUN mvn clean package -DskipTests -q

# SQLite JDBC normally extracts JNI into /tmp, which is noexec in production.
# Reuse the native library from the exact driver packaged into the app.
RUN set -eu; \
    app_jar="$(find /app/target -maxdepth 1 -name 'telegram-cleaner-*.jar')"; \
    jdbc_jar="$(jar tf "$app_jar" | grep -E '^BOOT-INF/lib/sqlite-jdbc-[^/]+\.jar$')"; \
    mkdir -p /app/sqlite-extract /app/sqlite-native; \
    cd /app/sqlite-extract; \
    jar xf "$app_jar" "$jdbc_jar"; \
    native="org/sqlite/native/Linux-Musl/$(uname -m)/libsqlitejdbc.so"; \
    jar xf "$jdbc_jar" "$native"; \
    test -s "$native"; \
    cp "$native" /app/sqlite-native/libsqlitejdbc.so; \
    chmod 0444 /app/sqlite-native/libsqlitejdbc.so

# Stage 2: Runtime
FROM eclipse-temurin:21-jre-alpine
# LABEL нужен для фильтрованного docker prune в CI/CD — чтобы не снести образы
# чужих проектов, живущих на том же хосте (external-service и др).
LABEL project=telegram-cleaner
WORKDIR /app
RUN apk add --no-cache curl && \
    addgroup -S -g 101 app && adduser -S -u 100 -G app app && \
    mkdir -p /data/import /data/export /data/stats && chown -R app:app /data
COPY --from=build --chown=app:app /app/target/telegram-cleaner-*.jar app.jar
COPY --from=build /app/sqlite-native/ /opt/tec-sqlite/
USER app

HEALTHCHECK --interval=10s --timeout=5s --retries=5 --start-period=30s \
    CMD curl -sf --max-time 3 http://localhost:8080/api/health || exit 1

# Явно ограничиваем heap под сервер 3 ГБ (mem_limit контейнера — 768m).
# Оставляем половину лимита под metaspace, JIT, стеки, нативные буферы и SQLite.
ENV JAVA_OPTS="-Xms256m -Xmx384m -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError"

EXPOSE 8080
STOPSIGNAL SIGTERM
ENTRYPOINT ["sh", "-c", "umask 077 && exec java $JAVA_OPTS -Dorg.sqlite.lib.path=/opt/tec-sqlite -jar app.jar"]
