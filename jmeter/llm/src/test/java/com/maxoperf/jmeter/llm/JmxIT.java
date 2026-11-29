package com.maxoperf.jmeter.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.sun.net.httpserver.HttpServer;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** The built jar inside a real, headless JMeter ($JMETER_HOME). */
class JmxIT {
    private static final String KEY = "sk-SENTINEL-1b2d4e";
    private static final Path JAR = Paths.get("target", "maxoperf-jmeter-llm-0.1.0.jar");
    private static final Path HOME = Paths.get(System.getenv("JMETER_HOME"));
    private static final String BASE = "-Jbase=http://localhost:" + System.getenv("TESTKIT_HTTP_PORT");

    @TempDir
    Path dir;

    @BeforeAll
    static void install() throws IOException {
        Files.copy(JAR, HOME.resolve("lib/ext").resolve(JAR.getFileName()), StandardCopyOption.REPLACE_EXISTING);
    }

    private static final class Run {
        Process process;
        Path out;
        Path jtl;
        Path log;
        Path console;

        void await() throws Exception {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "JMeter did not exit:\n" + read(console));
            assertEquals(0, process.exitValue(), read(console));
        }
    }

    private Run start(String name, Path plan, String... args) throws IOException {
        Run run = new Run();
        run.out = Files.createDirectory(dir.resolve(name));
        run.jtl = run.out.resolve("results.jtl");
        run.log = run.out.resolve("jmeter.log");
        run.console = run.out.resolve("console.txt");
        // The key goes in a property file: JMeter itself logs the value of every -J option.
        Path secrets = Files.write(dir.resolve(name + ".properties"),
                ("llm.apiKey=" + KEY + "\n").getBytes(StandardCharsets.UTF_8));
        List<String> command = new ArrayList<>(List.of(HOME.resolve("bin/jmeter").toString(), "-n",
                "-t", plan.toAbsolutePath().toString(), "-l", run.jtl.toString(), "-j", run.log.toString(),
                "-q", secrets.toString(), BASE));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(run.console.toFile()).directory(run.out.toFile());
        builder.environment().put("JVM_ARGS", System.getProperty("jacoco.child.agent", ""));
        builder.environment().put("HEAP", "-Xms64m -Xmx384m");
        run.process = builder.start();
        return run;
    }

    private static Path matrix() {
        return Paths.get("test", "llm-matrix.jmx");
    }

    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void assertCleanLog(Run run) throws IOException {
        String errors = read(run.log).lines().filter(line -> line.contains(" ERROR ") || line.contains(" FATAL "))
                .collect(Collectors.joining("\n"));
        assertEquals("", errors);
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

    private static long number(Map<String, String> row, String column) {
        return Long.parseLong(row.get(column));
    }

    private static String summary(Map<String, String> row) {
        return row.get("label") + " " + row.get("responseCode") + " " + row.get("success");
    }

    @Test
    void headlessMatrix() throws Exception {
        Run run = start("csv", matrix(), "-Jmatrix.threads=1", "-Jcontrol.threads=1",
                "-Jjmeter.save.saveservice.assertion_results_failure_message=true");
        run.await();
        List<Map<String, String>> rows = csv(run.jtl);

        List<String> expected = new ArrayList<>();
        for (String provider : new String[] {"openai", "anthropic"}) {
            expected.add(provider + "-ok 200 true");
            expected.add(provider + "-ok [ttft] 200 true");
            expected.add(provider + "-no-tokens 200 true");
            expected.add(provider + "-500 http_500 false");
        }
        expected.add("between 200 true"); // so the TTFT element after it adds nothing
        expected.add("control-ok 200 true");
        assertEquals(expected.stream().sorted().collect(Collectors.toList()),
                rows.stream().map(JmxIT::summary).sorted().collect(Collectors.toList()), read(run.jtl));

        Map<String, Map<String, String>> byLabel =
                rows.stream().collect(Collectors.toMap(row -> row.get("label"), row -> row));
        for (String provider : new String[] {"openai", "anthropic"}) {
            Map<String, String> ok = byLabel.get(provider + "-ok");
            long latency = number(ok, "Latency");
            assertTrue(latency >= 150 && latency <= 3000, "latency " + latency);
            assertTrue(number(ok, "elapsed") >= latency + 150, ok.toString());
            Map<String, String> ttft = byLabel.get(provider + "-ok [ttft]");
            assertTrue(number(ok, "bytes") > 300, "bytes received: " + ok);
            assertEquals(latency, number(ttft, "elapsed"));
            assertEquals(latency, number(ttft, "Latency"));
            assertEquals(ok.get("timeStamp"), ttft.get("timeStamp"));
            assertEquals(0, number(byLabel.get(provider + "-no-tokens"), "Latency"));
            assertEquals(0, number(byLabel.get(provider + "-500"), "Latency"));
        }
        assertNoKey(run);
        assertCleanLog(run);
    }

    /** CSV or XML results, jmeter.log and stdout: everything JMeter wrote into the run directory. */
    private static void assertNoKey(Run run) throws IOException {
        try (Stream<Path> files = Files.walk(run.out)) {
            for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
                assertFalse(read(file).contains("SENTINEL"), file.toString());
            }
        }
    }

    @Test
    void xmlResultsAndLogsHoldNoKey() throws Exception {
        List<String> args = new ArrayList<>(List.of("-Jmatrix.threads=1", "-Jsampleresult.timestamp.start=false"));
        for (String field : new String[] {"samplerData", "requestHeaders", "response_data", "responseHeaders",
            "url", "assertions", "response_data.on_error"}) {
            args.add("-Jjmeter.save.saveservice." + field + "=true");
        }
        args.add("-Jjmeter.save.saveservice.output_format=xml");
        Run run = start("xml", matrix(), args.toArray(new String[0]));
        run.await();

        String jtl = read(run.jtl);
        assertTrue(jtl.contains("mock-ok") && jtl.contains("t0 t1 t2 t3 t4 "), "request and response saved:\n" + jtl);
        assertNoKey(run);
        assertCleanLog(run);

        // timestamp.start=false: timeStamp is the end of the sample, the TTFT row still starts with it.
        Element results = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(run.jtl.toFile()).getDocumentElement();
        for (Node child = results.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element) {
                assertEquals("sample", child.getNodeName(), "standard JTL elements only");
            }
        }
        NodeList samples = results.getElementsByTagName("sample");
        Map<String, Element> byLabel = new LinkedHashMap<>();
        for (int i = 0; i < samples.getLength(); i++) {
            Element sample = (Element) samples.item(i);
            byLabel.put(sample.getAttribute("lb"), sample);
        }
        Element ok = byLabel.get("openai-ok");
        Element ttft = byLabel.get("openai-ok [ttft]");
        assertTrue(ok != null && ttft != null, "<sample lb=...> for both rows: " + byLabel.keySet());
        assertEquals(attribute(ok, "lt"), attribute(ttft, "t"));
        assertEquals(attribute(ok, "ts") - attribute(ok, "t"), attribute(ttft, "ts") - attribute(ttft, "t"), 2);
    }

    private static long attribute(Element element, String name) {
        return Long.parseLong(element.getAttribute(name));
    }

    @Test
    void testStopRecordsNoRow() throws Exception {
        Run run = start("stop", matrix(), "-Jstop.threads=1");
        long deadline = System.currentTimeMillis() + 40_000;
        while (!(Files.exists(run.log) && read(run.log).contains("Thread started: stop"))) {
            assertTrue(System.currentTimeMillis() < deadline && run.process.isAlive(), read(run.console));
            Thread.sleep(200);
        }
        Thread.sleep(2000);
        assertTrue(run.process.isAlive(), "the call is still in flight");
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] message = "StopTestNow".getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(message, message.length, InetAddress.getByName("localhost"), 4445));
        }
        long stopped = System.currentTimeMillis();
        run.await();
        assertTrue(System.currentTimeMillis() - stopped < 20_000);
        assertEquals(List.of(), csv(run.jtl), read(run.log));
        assertCleanLog(run);
    }

    @Test
    void sampleTimeoutRecordsTimeout() throws Exception {
        Run run = start("sampletimeout", matrix(), "-Jsampletimeout.threads=1");
        run.await();
        List<Map<String, String>> rows = csv(run.jtl);
        assertEquals(List.of("sample-timeout timeout false"),
                rows.stream().map(JmxIT::summary).collect(Collectors.toList()), read(run.log));
        assertTrue(number(rows.get(0), "elapsed") < 3000);
    }

    @Test
    void shippedExampleRuns() throws Exception {
        Run run = start("example", Paths.get("examples", "llm-chat.jmx"), "-Jllm.baseUrl=http://localhost:"
                + System.getenv("TESTKIT_HTTP_PORT") + "/openai/v1", "-Jllm.model=mock-ok");
        run.await();
        assertEquals(List.of("chat 200 true", "chat [ttft] 200 true"),
                csv(run.jtl).stream().map(JmxIT::summary).collect(Collectors.toList()), read(run.log));
        assertCleanLog(run);
    }

    /** __P without a default is "1": the example must send no key at all when none is given. */
    @Test
    void shippedExampleWithoutAKeySendsNone() throws Exception {
        List<String> auth = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            auth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.getRequestBody().readAllBytes();
            byte[] body = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Path out = Files.createDirectory(dir.resolve("nokey"));
            Process process = new ProcessBuilder(HOME.resolve("bin/jmeter").toString(), "-n",
                    "-t", Paths.get("examples", "llm-chat.jmx").toAbsolutePath().toString(),
                    "-j", out.resolve("jmeter.log").toString(),
                    "-Jllm.baseUrl=http://127.0.0.1:" + server.getAddress().getPort())
                    .redirectErrorStream(true).redirectOutput(out.resolve("console.txt").toFile())
                    .directory(out.toFile()).start();
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(List.of("null"), auth, read(out.resolve("console.txt")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jarHoldsOnlyThisPluginForJava11() throws IOException {
        int classes = 0;
        try (JarFile jar = new JarFile(JAR.toFile())) {
            assertTrue(jar.getEntry("META-INF/LICENSE") != null);
            assertTrue(jar.getEntry("META-INF/NOTICE") != null, "NOTICE travels with the jar");
            assertTrue(jar.getManifest().getMainAttributes().getValue("JMeter-Skip-Class-Scanning") == null);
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
        assertTrue(classes >= 6);
    }
}
