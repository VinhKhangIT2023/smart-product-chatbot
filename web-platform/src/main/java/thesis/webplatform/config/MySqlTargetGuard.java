package thesis.webplatform.config;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Prevent migrations on a different schema/instance or with unsafe local connection settings. */
public final class MySqlTargetGuard {
    private MySqlTargetGuard() {}

    public static void checkUrl(String url, boolean test) {
        checkUrlFor(url,test?"thesis_web_test":"thesis_web");
    }
    public static void checkStagingUrl(String url) {checkUrlFor(url,"thesis_web_aiu_staging");}
    public static void checkRehearsalUrl(String url) {checkUrlFor(url,"thesis_web_aiu07_rehearsal");}
    private static void checkUrlFor(String url,String database) {
        try {
            if (url == null || !url.startsWith("jdbc:mysql://")) {
                throw new IllegalArgumentException();
            }
            URI uri = URI.create(url.substring(5));
            if (!Set.of("localhost", "127.0.0.1").contains(uri.getHost())
                    || uri.getPort() != 3306 || !uri.getPath().equals("/" + database)
                    || uri.getUserInfo() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            Map<String, String> options = new HashMap<>();
            for (String part : uri.getRawQuery().split("&")) {
                String[] pair = part.split("=", 2);
                String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
                String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                if (options.putIfAbsent(key, value) != null) { throw new IllegalArgumentException(); }
            }
            if (!Set.of("REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY").contains(options.get("sslMode"))
                    || !"UTC".equals(options.get("connectionTimeZone"))
                    || !"true".equals(options.get("forceConnectionTimeZoneToSession"))
                    || options.keySet().stream().anyMatch(key -> !Set.of("sslMode", "connectionTimeZone", "forceConnectionTimeZoneToSession").contains(key))) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException ex) {
            // Never include a supplied JDBC URL in errors; it might contain credentials.
            throw new IllegalStateException("Database URL is outside the confirmed local target/TLS/UTC configuration.");
        }
    }

    public static void checkConnection(Connection connection, String expectedServerUuid, boolean test) throws SQLException {
        String database = test ? "thesis_web_test" : "thesis_web";
        checkConnectionFor(connection,expectedServerUuid,database);
    }
    public static void checkStagingConnection(Connection connection,String expectedServerUuid) throws SQLException {
        checkConnectionFor(connection,expectedServerUuid,"thesis_web_aiu_staging");
    }
    public static void checkRehearsalConnection(Connection connection,String expectedServerUuid) throws SQLException {
        checkConnectionFor(connection,expectedServerUuid,"thesis_web_aiu07_rehearsal","thesis_web_aiu07_migrator@localhost");
    }
    private static void checkConnectionFor(Connection connection,String expectedServerUuid,String database) throws SQLException {
        checkConnectionFor(connection,expectedServerUuid,database,database+"_migrator@localhost");
    }
    private static void checkConnectionFor(Connection connection,String expectedServerUuid,String database,String migrator) throws SQLException {
        try (var statement = connection.createStatement(); var row = statement.executeQuery(
                "SELECT DATABASE(), VERSION(), @@server_uuid, @@default_storage_engine, "
                        + "@@character_set_database, @@session.time_zone, @@session.sql_mode, CURRENT_USER()")) {
            if (!row.next() || !database.equals(row.getString(1)) || !"8.0.46".equals(row.getString(2))
                    || expectedServerUuid == null || expectedServerUuid.isBlank()
                    || !expectedServerUuid.equals(row.getString(3)) || !"InnoDB".equals(row.getString(4))
                    || !"utf8mb4".equals(row.getString(5))
                    || !Set.of("+00:00", "UTC").contains(row.getString(6))
                    || Arrays.stream(row.getString(7).split(",")).noneMatch("STRICT_TRANS_TABLES"::equals)
                    || !migrator.equals(row.getString(8))) {
                throw new IllegalStateException("Database identity/version/schema/session or migrator does not match the verified target.");
            }
        }
        try (var statement = connection.createStatement(); var row = statement.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")) {
            if (!row.next() || row.getString(2).isBlank()) {
                throw new IllegalStateException("Migration connection must use TLS.");
            }
        }
    }
}
