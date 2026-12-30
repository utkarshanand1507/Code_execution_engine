package com.utkarshanand.engine;

import com.utkarshanand.engine.sandbox.JavaWarmContainerPool;
import com.utkarshanand.engine.sandbox.WarmContainerPool;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class DockerExecutionService {

    private final SandboxProperties props;
    private final WarmContainerPool pythonPool;
    private final JavaWarmContainerPool javaPool;

    public DockerExecutionService(SandboxProperties props) {
        this(props, null, null);
    }

    @Autowired
    public DockerExecutionService(
            SandboxProperties props,
            @Autowired(required = false) WarmContainerPool pythonPool,
            @Autowired(required = false) JavaWarmContainerPool javaPool) {
        this.props = props;
        this.pythonPool = pythonPool;
        this.javaPool = javaPool;
    }

    public ExecutionResult execute(ExecutionRequest request) {
        String lang = resolveLanguage(request);
        if ("JAVA".equals(lang)) {
            return executeJava(request.code(), request.timeoutSeconds());
        }
        return executePython(request.code(), request.timeoutSeconds());
    }

    public ExecutionResult executeJava(String code, Integer requestedTimeoutSeconds) {
        long start = System.currentTimeMillis();
        int timeoutSec = resolveTimeout(requestedTimeoutSeconds);

        if (javaPool != null && javaPool.isEnabled()) {
            try (JavaWarmContainerPool.Lease lease = javaPool.acquire(Duration.ofSeconds(20))) {
                WarmContainerPool.ExecResult res = javaPool.execInLease(lease, code, timeoutSec);
                long elapsed = System.currentTimeMillis() - start;
                if (res.timedOut()) {
                    return new ExecutionResult(
                            "TIMEOUT", -1, "",
                            "Java execution timed out after " + timeoutSec + "s", elapsed
                    );
                }
                String status = (res.exitCode() == 0) ? "OK" : "ERROR";
                String stdout = (res.exitCode() == 0) ? res.output() : "";
                String stderr = (res.exitCode() == 0) ? "" : res.output();
                return new ExecutionResult(status, res.exitCode(), stdout, stderr, elapsed);
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - start;
                return new ExecutionResult("ERROR", -1, "", e.getMessage(), elapsed);
            }
        }
        return new ExecutionResult("ERROR", -1, "", "Java sandbox pool is disabled", System.currentTimeMillis() - start);
    }

    public ExecutionResult executePython(String code) {
        return executePython(code, null);
    }

    public ExecutionResult executePython(String code, Integer requestedTimeoutSeconds) {
        long start = System.currentTimeMillis();
        int timeoutSec = resolveTimeout(requestedTimeoutSeconds);

        if (pythonPool != null) {
            try (WarmContainerPool.Lease lease = pythonPool.acquire(Duration.ofSeconds(15))) {
                WarmContainerPool.ExecResult res = pythonPool.execInLease(lease, code, timeoutSec);
                long elapsed = System.currentTimeMillis() - start;
                if (res.timedOut()) {
                    return new ExecutionResult(
                            "TIMEOUT", -1, "",
                            "Execution timed out after " + timeoutSec + "s", elapsed
                    );
                }
                String status = (res.exitCode() == 0) ? "OK" : "ERROR";
                String stdout = (res.exitCode() == 0) ? res.output() : "";
                String stderr = (res.exitCode() == 0) ? "" : res.output();
                return new ExecutionResult(status, res.exitCode(), stdout, stderr, elapsed);
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - start;
                return new ExecutionResult("ERROR", -1, "", e.getMessage(), elapsed);
            }
        }

        String containerName = "cee-" + UUID.randomUUID();
        SandboxProperties.Docker dockerProps = props.docker();
        String network = (dockerProps != null && dockerProps.network() != null && !dockerProps.network().isBlank())
                ? dockerProps.network() : "none";
        String cpus = (dockerProps != null && dockerProps.cpus() != null && !dockerProps.cpus().isBlank())
                ? dockerProps.cpus() : "1";
        String memory = (dockerProps != null && dockerProps.memory() != null && !dockerProps.memory().isBlank())
                ? dockerProps.memory() : "256m";
        int pidsLimit = (dockerProps != null && dockerProps.pidsLimit() > 0)
                ? dockerProps.pidsLimit() : 64;

        List<String> cmd = new ArrayList<>(List.of(
                "docker", "run", "-i", "--rm",
                "--name", containerName,
                "--network", network,
                "--cpus", cpus,
                "--memory", memory,
                "--pids-limit", String.valueOf(pidsLimit)
        ));

        if (dockerProps != null) {
            if (dockerProps.memorySwap() != null && !dockerProps.memorySwap().isBlank()) {
                cmd.add("--memory-swap");
                cmd.add(dockerProps.memorySwap());
            }
            if (dockerProps.user() != null && !dockerProps.user().isBlank()) {
                cmd.add("--user");
                cmd.add(dockerProps.user());
            }
            if (dockerProps.init()) cmd.add("--init");
            if (dockerProps.capDropAll()) cmd.add("--cap-drop=ALL");
            if (dockerProps.noNewPrivileges()) cmd.add("--security-opt=no-new-privileges");
            if (dockerProps.readOnly()) {
                cmd.add("--read-only");
                if (dockerProps.tmpfs() != null && !dockerProps.tmpfs().isBlank()) {
                    cmd.add("--tmpfs");
                    cmd.add(dockerProps.tmpfs());
                }
            }
        }

        String image = (props.image() != null && !props.image().isBlank())
                ? props.image() : "python:3.12-alpine";
        cmd.add(image);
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
                return new ExecutionResult("TIMEOUT", -1, "", "Execution timed out after " + timeoutSec + "s", elapsed);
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

    private int resolveTimeout(Integer requestedTimeoutSeconds) {
        int defaultTimeout = Math.max(1, props.defaultTimeoutSeconds());
        int maxTimeout = Math.max(defaultTimeout, props.maxTimeoutSeconds());
        return (requestedTimeoutSeconds == null)
                ? defaultTimeout
                : Math.min(Math.max(requestedTimeoutSeconds, 1), maxTimeout);
    }

    private String resolveLanguage(ExecutionRequest request) {
        if (request == null) return "PYTHON";
        try {
            Method m = request.getClass().getMethod("language");
            Object val = m.invoke(request);
            if (val != null) return val.toString().trim().toUpperCase(Locale.ROOT);
        } catch (ReflectiveOperationException ignored) {
        }
        return "PYTHON";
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
                if (n > 0 && totalRead >= maxBytes) truncated = true;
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
