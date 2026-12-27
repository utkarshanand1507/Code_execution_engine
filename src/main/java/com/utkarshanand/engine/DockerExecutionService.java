package com.utkarshanand.engine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;

@Service
public class DockerExecutionService {

    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private final SandboxProperties sandbox;
    private final ExecutorService streamPool = Executors.newCachedThreadPool();

    public DockerExecutionService(SandboxProperties sandbox) {
        this.sandbox = sandbox;
    }

    public ExecutionResult execute(ExecutionRequest request) {
        long startNanos = System.nanoTime();
        String jobId = UUID.randomUUID().toString().substring(0, 8);
        String containerName = "cee-" + jobId;

        Path scratchRoot = Path.of(
            (sandbox.scratchRoot() == null || sandbox.scratchRoot().isBlank())
                ? System.getProperty("java.io.tmpdir")
                : sandbox.scratchRoot()
        );
        Path jobDir = scratchRoot.resolve(containerName);

        try {
            Files.createDirectories(jobDir);
            Files.writeString(jobDir.resolve("Main.java"), request.code(), StandardCharsets.UTF_8);

            int timeoutSeconds = (request.timeoutSeconds() != null && request.timeoutSeconds() > 0)
                ? request.timeoutSeconds()
                : Math.max(1, sandbox.defaultTimeoutSeconds());

            List<String> command = buildDockerCommand(jobDir, containerName);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(false);

            Process process = builder.start();

            Future<String> stdoutFuture = streamPool.submit(readBounded(process.getInputStream()));
            Future<String> stderrFuture = streamPool.submit(readBounded(process.getErrorStream()));

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();

            if (!finished) {
                forceRemoveContainer(containerName);
                process.destroyForcibly();
                cancelQuietly(stdoutFuture);
                cancelQuietly(stderrFuture);
                return new ExecutionResult(
                    "TIMEOUT",
                    -1,
                    "",
                    "Execution timed out after " + timeoutSeconds + "s",
                    elapsedMs
                );
            }

            String stdout = awaitStream(stdoutFuture);
            String stderr = awaitStream(stderrFuture);
            int exitCode = process.exitValue();

            String status = switch (exitCode) {
                case 0 -> "OK";
                case 1 -> stderr.contains("error:") ? "COMPILE_ERROR" : "RUNTIME_ERROR";
                default -> "RUNTIME_ERROR";
            };

            return new ExecutionResult(status, exitCode, stdout, stderr, elapsedMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            forceRemoveContainer(containerName);
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            return new ExecutionResult("SYSTEM_ERROR", -1, "", "Execution interrupted", elapsedMs);
        } catch (IOException e) {
            forceRemoveContainer(containerName);
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            return new ExecutionResult("SYSTEM_ERROR", -1, "", e.getMessage(), elapsedMs);
        } finally {
            deleteRecursively(jobDir);
        }
    }

    private List<String> buildDockerCommand(Path jobDir, String containerName) {
        String mountPath = jobDir.toAbsolutePath().toString().replace('\\', '/');
        String image = (sandbox.image() == null || sandbox.image().isBlank())
            ? "eclipse-temurin:21-jdk"
            : sandbox.image();

        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(containerName);
        cmd.add("--network");
        cmd.add(sandbox.network());
        cmd.add("--memory");
        cmd.add(sandbox.memory());
        cmd.add("--cpus");
        cmd.add(sandbox.cpus());
        cmd.add("--pids-limit");
        cmd.add(String.valueOf(sandbox.pidsLimit()));
        cmd.add("--read-only");
        cmd.add("--cap-drop=ALL");
        cmd.add("--security-opt=no-new-privileges");
        cmd.add("--tmpfs");
        cmd.add("/tmp:rw,noexec,nosuid,size=32m");
        cmd.add("-v");
        cmd.add(mountPath + ":/workspace");
        cmd.add("-w");
        cmd.add("/workspace");
        cmd.add(image);
        cmd.add("sh");
        cmd.add("-c");
        cmd.add("javac Main.java && java Main");
        return cmd;
    }

    private Callable<String> readBounded(InputStream input) {
        return () -> {
            byte[] buffer = new byte[4096];
            int total = 0;
            StringBuilder out = new StringBuilder();
            int read;
            while ((read = input.read(buffer)) != -1) {
                int allowed = Math.min(read, MAX_OUTPUT_BYTES - total);
                if (allowed > 0) {
                    out.append(new String(buffer, 0, allowed, StandardCharsets.UTF_8));
                    total += allowed;
                }
            }
            if (total >= MAX_OUTPUT_BYTES) {
                out.append("\n[output truncated]");
            }
            return out.toString();
        };
    }

    private String awaitStream(Future<String> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (ExecutionException | TimeoutException e) {
            return "";
        }
    }

    private void cancelQuietly(Future<String> future) {
        future.cancel(true);
    }

    private void forceRemoveContainer(String containerName) {
        try {
            new ProcessBuilder("docker", "rm", "-f", containerName)
                .redirectErrorStream(true)
                .start()
                .waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        }
    }

    private void deleteRecursively(Path root) {
        if (Files.notExists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder())
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                });
        } catch (IOException ignored) {
        }
    }
}