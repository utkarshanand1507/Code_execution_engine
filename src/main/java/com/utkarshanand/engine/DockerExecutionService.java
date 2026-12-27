package com.utkarshanand.engine;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

@Service
public class DockerExecutionService {

    private final SandboxProperties props;

    public DockerExecutionService(SandboxProperties props) {
        this.props = props;
    }

    public ExecutionResult execute(ExecutionRequest request) {
        return executePython(request.code(), request.timeoutSeconds());
    }

    public ExecutionResult executePython(String code) {
        return executePython(code, null);
    }

    public ExecutionResult executePython(String code, Integer requestedTimeoutSeconds) {
        long start = System.currentTimeMillis();
        String containerName = "cee-" + UUID.randomUUID();

        int defaultTimeout = Math.max(1, props.defaultTimeoutSeconds());
        int maxTimeout = Math.max(defaultTimeout, props.maxTimeoutSeconds());
        int timeoutSec = (requestedTimeoutSeconds == null)
                ? defaultTimeout
                : Math.min(Math.max(requestedTimeoutSeconds, 1), maxTimeout);

        List<String> cmd = new ArrayList<>(List.of(
                "docker", "run", "-i", "--rm",
                "--name", containerName,
                "--network", props.docker().network(),
                "--cpus", props.docker().cpus(),
                "--memory", props.docker().memory(),
                "--pids-limit", String.valueOf(props.docker().pidsLimit())
        ));

        if (props.docker().memorySwap() != null && !props.docker().memorySwap().isBlank()) {
            cmd.add("--memory-swap");
            cmd.add(props.docker().memorySwap());
        }
        if (props.docker().user() != null && !props.docker().user().isBlank()) {
            cmd.add("--user");
            cmd.add(props.docker().user());
        }
        if (props.docker().init()) {
            cmd.add("--init");
        }
        if (props.docker().capDropAll()) {
            cmd.add("--cap-drop=ALL");
        }
        if (props.docker().noNewPrivileges()) {
            cmd.add("--security-opt=no-new-privileges");
        }
        if (props.docker().readOnly()) {
            cmd.add("--read-only");
            if (props.docker().tmpfs() != null && !props.docker().tmpfs().isBlank()) {
                cmd.add("--tmpfs");
                cmd.add(props.docker().tmpfs());
            }
        }

        cmd.add(props.image());
        cmd.add("python");
        cmd.add("-");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);

        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        try {
            Process process = pb.start();

            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(code.getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }

            int maxBytes = Math.max(1024, props.maxOutputBytes());
            Future<String> outputFuture = readerPool.submit(() -> readCappedOutput(process.getInputStream(), maxBytes));

            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            long elapsed = System.currentTimeMillis() - start;

            if (!finished) {
                process.destroyForcibly();
                forceRemoveContainer(containerName);
                outputFuture.cancel(true);
                return new ExecutionResult(
                        "TIMEOUT", -1, "",
                        "Execution timed out after " + timeoutSec + "s", elapsed
                );
            }

            String output = outputFuture.get(2, TimeUnit.SECONDS);
            int exitCode = process.exitValue();
            String status = (exitCode == 0) ? "OK" : "ERROR";
            return new ExecutionResult(status, exitCode, output, "", elapsed);
        } catch (Exception e) {
            forceRemoveContainer(containerName);
            long elapsed = System.currentTimeMillis() - start;
            return new ExecutionResult("ERROR", -1, "", e.getMessage(), elapsed);
        } finally {
            readerPool.shutdownNow();
        }
    }

    private String readCappedOutput(InputStream in, int maxBytes) throws Exception {
        byte[] buffer = new byte[4096];
        int totalRead = 0;
        boolean truncated = false;
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buffer)) != -1) {
                if (totalRead < maxBytes) {
                    int toCopy = Math.min(n, maxBytes - totalRead);
                    out.write(buffer, 0, toCopy);
                    totalRead += toCopy;
                }
                if (n > 0 && totalRead >= maxBytes) {
                    truncated = true;
                }
            }
        }

        String text = out.toString(StandardCharsets.UTF_8);
        return truncated ? text + "\n[output truncated]" : text;
    }

    private void forceRemoveContainer(String containerName) {
        try {
            Process rm = new ProcessBuilder("docker", "rm", "-f", containerName)
                    .redirectErrorStream(true)
                    .start();
            rm.waitFor(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }
}