package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The built jar inside a real, headless JMeter ($JMETER_HOME). */
class JmxIT {
    private static final Path JAR = Paths.get("target", "maxoperf-jmeter-oauth2-0.1.0.jar");
    private static final Path HOME = Paths.get(System.getenv("JMETER_HOME"));
    private static final String PORT = System.getenv("TESTKIT_HTTP_PORT");
    private static final Pattern ISSUED_TOKEN = Pattern.compile("\\b[ar]t-[A-Za-z0-9_-]{20,}");
    private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";

    @TempDir
    Path dir;

    @BeforeAll
    static void install() throws IOException {
        Files.copy(JAR, HOME.resolve("lib/ext").resolve(JAR.getFileName()), StandardCopyOption.REPLACE_EXISTING);
    }

    @BeforeEach
    void stats() {
        Support.resetStats();
    }

    private static String read(Path file) throws IOException {
        return Files.exists(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
    }

    private static final class Run {
        Process process;
        Path jtl;
        Path log;
        Path console;

        /** Waits for a line JMeter prints while a login is pending. */
        String printed(String regex) throws Exception {
            long deadline = System.currentTimeMillis() + 60_000;
            while (true) {
                Matcher matcher = Pattern.compile(regex + "\\r?\\n").matcher(read(console));
                if (matcher.find()) {
                    return matcher.group(1);
                }
                assertTrue(System.currentTimeMillis() < deadline && process.isAlive(), read(console));
                Thread.sleep(200);
            }
        }

        /** Waits for the end and checks that nothing secret was written. */
        List<Map<String, String>> finish() throws Exception {
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("JMeter did not exit:\n" + read(console));
            }
            assertEquals(0, process.exitValue(), read(console));
            for (Path file : new Path[] {jtl, log, console}) {
                String text = read(file);
                assertFalse(text.contains("SENTINEL"), file + ": " + text);
                assertFalse(text.contains("mock-secret"), file + ": " + text);
                assertFalse(text.contains("wonderland"), file + ": " + text);
                assertFalse(text.contains("code_verifier"), file + ": " + text);
                assertFalse(ISSUED_TOKEN.matcher(text).find(), file + ": " + text);
            }
            return csv(jtl);
        }
    }

    private Run start(String name, String plan, String... properties) throws IOException {
        Run run = new Run();
        Path out = Files.createDirectory(dir.resolve(name));
        run.jtl = out.resolve("results.jtl");
        run.log = out.resolve("jmeter.log");
        run.console = out.resolve("console.txt");
        // A property file, not -J: JMeter logs every -J value.
        Path file = Files.write(dir.resolve(name + ".properties"),
                String.join("\n", properties).getBytes(StandardCharsets.UTF_8));
        ProcessBuilder builder = new ProcessBuilder(HOME.resolve("bin/jmeter").toString(), "-n",
                "-t", Paths.get(plan).toAbsolutePath().toString(), "-l", run.jtl.toString(),
                "-j", run.log.toString(), "-q", file.toString())
                .redirectErrorStream(true).redirectOutput(run.console.toFile()).directory(out.toFile());
        builder.environment().put("JVM_ARGS", System.getProperty("jacoco.child.agent", ""));
        builder.environment().put("HEAP", "-Xms64m -Xmx384m");
        run.process = builder.start();
        return run;
    }

    /** Rows of a CSV JTL, as column name to value. Handles quoted fields. */
    private static List<Map<String, String>> csv(Path jtl) throws IOException {
        List<List<String>> lines = new ArrayList<>();
        List<String> line = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (char c : read(jtl).toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && (c == ',' || c == '\n')) {
                line.add(field.toString());
                field.setLength(0);
                if (c == '\n') {
                    lines.add(line);
                    line = new ArrayList<>();
                }
            } else {
                field.append(c);
            }
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (List<String> values : lines.subList(1, lines.size())) {
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 0; i < values.size(); i++) {
                row.put(lines.get(0).get(i), values.get(i));
            }
            rows.add(row);
        }
        return rows;
    }

    private static void allPass(List<Map<String, String>> rows, int expected) {
        assertEquals(expected, rows.size());
        assertEquals(Collections.emptyList(), rows.stream().filter(r -> !"true".equals(r.get("success"))
                || !r.get("responseCode").matches("200|302")).limit(3).collect(Collectors.toList()));
    }

    private static String port() {
        return "port=" + PORT;
    }

    @Test
    void manyThreadsShareOneToken() throws Exception {
        allPass(start("shared", "test/shared.jmx", port()).finish(), 1000);
        assertEquals(1, Support.tokenRequests("client_credentials"));
    }

    @Test
    void tokenIsRefreshedWithinOneThreadGroupIteration() throws Exception {
        Run run = start("refresh", "test/refresh.jmx", port());
        // the sampler query holds the token (by design of this plan), so only status is checked
        assertTrue(run.process.waitFor(90, TimeUnit.SECONDS));
        List<Map<String, String>> rows = csv(run.jtl);
        allPass(rows, 40);
        long span = Long.parseLong(rows.get(39).get("timeStamp")) - Long.parseLong(rows.get(0).get("timeStamp"));
        assertTrue(span > 15_000, "outlived the 12 s token: " + span);
        assertTrue(Support.tokenRequests("client_credentials") >= 2);
    }

    @Test
    void failedTokenFailsEveryDependentSampleAndTheTestGoesOn() throws Exception {
        List<Map<String, String>> rows = start("failure", "test/failure.jmx", port()).finish();
        List<Map<String, String>> dependent =
                rows.stream().filter(r -> "protected".equals(r.get("label"))).collect(Collectors.toList());
        assertTrue(dependent.size() > 100, "kept running: " + dependent.size());
        for (Map<String, String> row : dependent) {
            assertEquals("false", row.get("success"));
            assertEquals("OAuth2 token error [api]: status=400 error=invalid_scope", row.get("failureMessage"));
        }
        assertTrue(rows.stream().filter(r -> "plain".equals(r.get("label")))
                .allMatch(r -> "true".equals(r.get("success"))), "other samples are not failed");
        assertEquals(1, Support.tokenRequests("client_credentials"));
    }

    @Test
    void wrongSecretNeverShowsTheSecret() throws Exception {
        List<Map<String, String>> rows = start("wrong", "test/shared.jmx", port(), "secret=SENTINEL-s3cr3t").finish();
        assertEquals(1000, rows.size());
        assertTrue(rows.stream().allMatch(r -> "false".equals(r.get("success"))
                && r.get("failureMessage").endsWith("status=401 error=invalid_client")), rows.get(0).toString());
    }

    @Test
    void passwordArgumentsGiveEachUserItsOwnToken() throws Exception {
        StringBuilder users = new StringBuilder();
        for (int i = 1; i <= 5; i++) {
            users.append("user").append(i).append(",pw").append(i).append('\n');
        }
        Path file = Files.write(dir.resolve("users.csv"), users.toString().getBytes(StandardCharsets.UTF_8));
        allPass(start("pervu", "test/pervu.jmx", port(), "csv=" + file).finish(), 20);
        assertEquals(5, Support.tokenRequests("password"));
    }

    private static String[] scriptedProperties() {
        return new String[] {"api.port=" + PORT, "api.path=/oauth/protected", "oauth.loginPort=" + PORT,
            "api.protocol=http", "oauth.loginProtocol=http",
            "oauth.tokenUrl=" + Support.TESTKIT + "/oauth/token",
            "oauth.authorizationUrl=" + Support.TESTKIT + "/oauth/authorize", "oauth.clientId=mock-client",
            "oauth.clientSecret=mock-secret", "oauth.username=alice", "oauth.password=wonderland"};
    }

    /** The shipped scripted example */
    @Test
    void scriptedExample() throws Exception {
        List<Map<String, String>> rows =
                start("scripted", "examples/pkce-scripted.jmx", scriptedProperties()).finish();
        allPass(rows, 16);
        assertEquals(4, Support.tokenRequests("authorization_code"), "one per login: 2 users x 2 loops");
    }

    @Test
    void clientCredentialsExample() throws Exception {
        allPass(start("example", "examples/client-credentials.jmx", "api.port=" + PORT,
                "api.protocol=http", "api.path=/oauth/protected", "oauth.tokenUrl=" + Support.TESTKIT + "/oauth/token",
                "oauth.clientId=mock-client", "oauth.clientSecret=mock-secret").finish(), 10);
        assertEquals(1, Support.tokenRequests("client_credentials"));
    }

    @Test
    void examplesDefaultToHttps() throws IOException {
        for (String plan : new String[] {"client-credentials.jmx", "pkce-scripted.jmx"}) {
            String text = read(Paths.get("examples", plan));
            assertFalse(text.contains(">http<"), plan);
            assertFalse(text.contains(",80)"), plan + ": port 80 would defeat the https default");
            assertTrue(text.contains("${__P(api.protocol,https)}"), plan);
            assertTrue(text.contains("${__P(oauth.clientSecret,)}"), plan + ": __P without a default is 1");
        }
        assertTrue(read(Paths.get("examples", "pkce-scripted.jmx")).contains("${__P(oauth.loginProtocol,https)}"));
    }

    @Test
    void interactiveLoginUnderNonGuiMode() throws Exception {
        Run run = start("interactive", "test/login.jmx", port(), "grant=authorization_code_interactive");
        String url = run.printed("Open this URL to log in: (\\S+)");
        URI.create(url);
        assertEquals(200, Support.get(Support.login(url, "alice", "wonderland")).statusCode());
        allPass(run.finish(), 6);
        assertEquals(1, Support.tokenRequests("authorization_code"));
    }

    @Test
    void deviceLoginUnderNonGuiMode() throws Exception {
        Run run = start("device", "test/login.jmx", port(), "grant=device_code");
        String code = run.printed("enter code (\\S+)");
        assertEquals(200, Support.post(Support.TESTKIT + "/oauth/device/approve", "user_code=" + code).statusCode());
        allPass(run.finish(), 6);
        assertTrue(Support.tokenRequests(DEVICE_GRANT) >= 1);
    }

    @Test
    void jarHoldsOnlyThisPluginForJava11() throws IOException {
        int classes = 0;
        try (JarFile jar = new JarFile(JAR.toFile())) {
            assertNotNull(jar.getEntry("META-INF/LICENSE"));
            assertNotNull(jar.getEntry("META-INF/NOTICE"), "NOTICE travels with the jar");
            assertNotNull(jar.getEntry("META-INF/services/org.apache.jmeter.functions.Function"));
            assertNull(jar.getManifest().getMainAttributes().getValue("JMeter-Skip-Class-Scanning"));
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                assertTrue(name.startsWith("META-INF/") || "com/".equals(name) || name.startsWith("com/maxoperf/"),
                        name);
                if (name.endsWith(".class")) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        DataInputStream data = new DataInputStream(in);
                        data.readInt(); // magic
                        data.readUnsignedShort(); // minor
                        assertEquals(55, data.readUnsignedShort(), name);
                        classes++;
                    }
                }
            }
        }
        assertTrue(classes >= 10);
    }
}
