package com.utkarshanand.engine.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DockerApiClient {

    private static final Pattern ID_PATTERN = Pattern.compile("\"Id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern EXIT_PATTERN = Pattern.compile("\"ExitCode\"\\s*:\\s*(-?\\d+)");

    private final boolean enabled;
    private final String baseUrl;
    private final HttpClient http;

    public DockerApiClient(
            @Value("${sandbox.docker.api.enabled:false}") boolean enabled,
            @Value("${sandbox.docker.api.base-url:http://localhost:2375}") String baseUrl) {
        this.enabled = enabled;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(500))
                .build();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ApiExecResult exec(String containerName, List<String> cmd, Duration timeout)
            throws IOException, InterruptedException {
        String execId = createExec(containerName, cmd);
        String demuxed = startExecDemuxed(execId, timeout);
        int exitCode = inspectExitCode(execId);
        return new ApiExecResult(exitCode, demuxed);
    }

    private String createExec(String containerName, List<String> cmd) throws IOException, InterruptedException {
        String body = "{\"AttachStdin\":false,\"AttachStdout\":true,\"AttachStderr\":true,\"Cmd\":" + toJsonArray(cmd) + "}";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/containers/" + containerName + "/exec"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("Engine API exec create failed: HTTP " + resp.statusCode() + " " + resp.body());
        }
        Matcher m = ID_PATTERN.matcher(resp.body());
        if (!m.find()) {
            throw new IOException("Missing exec Id in response: " + resp.body());
        }
        return m.group(1);
    }

    private String startExecDemuxed(String execId, Duration timeout) throws IOException, InterruptedException {
        String body = "{\"Detach\":false,\"Tty\":false}";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/exec/" + execId + "/start"))
                .header("Content-Type", "application/json")
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("Engine API exec start failed: HTTP " + resp.statusCode());
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = resp.body()) {
            byte[] hdr = new byte[8];
            while (true) {
                int readHdr = readFully(in, hdr, 8);
                if (readHdr < 8) break;
                int frameLen = ((hdr[4] & 0xFF) << 24)
                        | ((hdr[5] & 0xFF) << 16)
                        | ((hdr[6] & 0xFF) << 8)
                        | (hdr[7] & 0xFF);
                if (frameLen < 0 || frameLen > 16 * 1024 * 1024) break;
                byte[] payload = new byte[frameLen];
                int n = readFully(in, payload, frameLen);
                if (n > 0) out.write(payload, 0, n);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private int inspectExitCode(String execId) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/exec/" + execId + "/json"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("Engine API exec inspect failed: HTTP " + resp.statusCode());
        }
        Matcher m = EXIT_PATTERN.matcher(resp.body());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static String toJsonArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(escapeJson(items.get(i))).append('"');
        }
        return sb.append(']').toString();
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    public record ApiExecResult(int exitCode, String output) {}
}
