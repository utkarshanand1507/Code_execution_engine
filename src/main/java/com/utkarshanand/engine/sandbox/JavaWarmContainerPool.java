package com.utkarshanand.engine.sandbox;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class JavaWarmContainerPool {

    public static final class Lease implements AutoCloseable {
        public final String containerName;
        public final String jobDir;
        private final JavaWarmContainerPool pool;
        private final PoolSlot slot;
        private boolean poisoned = false;
        private boolean closed = false;

        private Lease(JavaWarmContainerPool pool, PoolSlot slot, String jobDir) {
            this.pool = pool;
            this.slot = slot;
            this.containerName = slot.name;
            this.jobDir = jobDir;
        }

        public void markPoisoned() {
            this.poisoned = true;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                pool.release(this);
            }
        }
    }

    private static final class PoolSlot {
        final String name;
        int jobsRun;
        PoolSlot(String name) { this.name = name; }
    }

    private final boolean enabled;
    private final String image;
    private final int poolSize;
    private final int maxJobsPerContainer;
    private final String memory;
    private final DockerApiClient apiClient;
    private final BlockingQueue<PoolSlot> idleQueue;
    private final AtomicInteger seq = new AtomicInteger(0);

    public JavaWarmContainerPool(
            @Value("${sandbox.java.enabled:true}") boolean enabled,
            @Value("${sandbox.java.image:eclipse-temurin:21-jdk}") String image,
            @Value("${sandbox.java.size:2}") int poolSize,
            @Value("${sandbox.java.max-jobs-per-container:30}") int maxJobsPerContainer,
            @Value("${sandbox.java.memory:512m}") String memory) {
        this.enabled = enabled;
        this.image = image;
        this.poolSize = Math.max(1, poolSize);
        this.maxJobsPerContainer = Math.max(1, maxJobsPerContainer);
        this.memory = (memory == null || memory.isBlank()) ? "512m" : memory;
        this.apiClient = null;
        this.idleQueue = new ArrayBlockingQueue<>(this.poolSize);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public JavaWarmContainerPool(
            @Value("${sandbox.java.enabled:true}") boolean enabled,
            @Value("${sandbox.java.image:eclipse-temurin:21-jdk}") String image,
            @Value("${sandbox.java.size:4}") int poolSize,
            @Value("${sandbox.java.max-jobs-per-container:30}") int maxJobsPerContainer,
            @Value("${sandbox.java.memory:512m}") String memory,
            @org.springframework.beans.factory.annotation.Autowired(required = false) DockerApiClient apiClient) {
        this.enabled = enabled;
        this.image = image;
        this.poolSize = Math.max(1, poolSize);
        this.maxJobsPerContainer = Math.max(1, maxJobsPerContainer);
        this.memory = (memory == null || memory.isBlank()) ? "512m" : memory;
        this.apiClient = apiClient;
        this.idleQueue = new ArrayBlockingQueue<>(this.poolSize);
    }

    @PostConstruct

    public void warmUp() throws IOException, InterruptedException {
        if (!enabled) return;
        for (int i = 0; i < poolSize; i++) {
            idleQueue.put(createHardenedContainer());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Lease acquire(Duration timeout) throws InterruptedException, IOException {
        PoolSlot slot = idleQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (slot == null) {
            throw new IOException("Timed out waiting for warm Java sandbox container");
        }
        String jobDir = "/tmp/java-job-" + UUID.randomUUID().toString().replace("-", "");
        runExec(slot.name, List.of("sh", "-c", "mkdir -p " + jobDir + " && chmod 700 " + jobDir));
        return new Lease(this, slot, jobDir);
    }

    public WarmContainerPool.ExecResult execInLease(Lease lease, String javaCode, int timeoutSeconds)
            throws IOException, InterruptedException {
        String b64 = java.util.Base64.getEncoder()
                .encodeToString(javaCode.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        String runCmd = "printf '%s' '" + b64 + "' | base64 -d > " + lease.jobDir + "/Main.java"
                + " && cd " + lease.jobDir
                + " && javac Main.java"
                + " && timeout " + timeoutSeconds + " java -XX:+UseSerialGC -Xmx256m Main";

        if (apiClient != null && apiClient.isEnabled()) {
            long startNs = System.nanoTime();
            try {
                DockerApiClient.ApiExecResult r = apiClient.exec(
                        lease.containerName, List.of("sh", "-c", runCmd), Duration.ofSeconds(timeoutSeconds + 15L));
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                if (r.exitCode() == 124) {
                    lease.markPoisoned();
                    return new WarmContainerPool.ExecResult(-1, r.output(), elapsedMs, true);
                }
                if (r.exitCode() == 137) lease.markPoisoned();
                return new WarmContainerPool.ExecResult(r.exitCode(), r.output(), elapsedMs, false);
            } catch (IOException ignored) {
                // Fall back to CLI docker exec if TCP Engine API is not exposed
            }
        }
        List<String> cmd = List.of("docker", "exec", lease.containerName, "sh", "-c", runCmd);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        long start = System.nanoTime();
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes());
        int exitCode = p.waitFor();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        if (exitCode == 124) {
            lease.markPoisoned();
            return new WarmContainerPool.ExecResult(-1, output, elapsedMs, true);
        }
        if (exitCode == 137) {
            lease.markPoisoned();
        }
        return new WarmContainerPool.ExecResult(exitCode, output, elapsedMs, false);
    }

    private void release(Lease lease) {
        PoolSlot slot = lease.slot;
        try {
            runExecQuiet(lease.containerName, List.of("sh", "-c", "rm -rf " + lease.jobDir));
            if (lease.poisoned) {
                replaceContainer(lease.containerName);
                slot = createHardenedContainer();
            } else {
                slot.jobsRun++;
                if (slot.jobsRun >= maxJobsPerContainer) {
                    replaceContainer(lease.containerName);
                    slot = createHardenedContainer();
                }
            }
        } catch (Exception e) {
            try { replaceContainer(lease.containerName); } catch (Exception ignored) {}
            try { slot = createHardenedContainer(); } catch (Exception ignored) {}
        } finally {
            idleQueue.offer(slot);
        }
    }

    private PoolSlot createHardenedContainer() throws IOException, InterruptedException {
        String name = "cee-java-pool-" + seq.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 6);
        List<String> cmd = List.of(
            "docker", "run", "-d", "--rm",
            "--name", name,
            "--network=none",
            "--memory=" + memory,
            "--memory-swap=" + memory,
            "--pids-limit=128",
            "--read-only",
            "--cap-drop=ALL",
            "--tmpfs", "/tmp:rw,nosuid,size=128m",
            image,
            "sh", "-c", "trap 'exit 0' TERM INT; while true; do sleep 3600; done"
        );
        Process p = new ProcessBuilder(cmd).inheritIO().start();
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("Failed to start warm Java container, exit=" + code);
        }
        return new PoolSlot(name);
    }

    private void replaceContainer(String name) throws IOException, InterruptedException {
        new ProcessBuilder("docker", "rm", "-f", name).start().waitFor();
    }

    private void runExec(String containerName, List<String> innerCmd) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("exec");
        cmd.add(containerName);
        cmd.addAll(innerCmd);
        Process p = new ProcessBuilder(cmd).start();
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("docker exec failed with code " + code);
        }
    }

    private void runExecQuiet(String containerName, List<String> innerCmd) {
        try { runExec(containerName, innerCmd); } catch (Exception ignored) {}
    }

    @PreDestroy
    public void shutdown() {
        List<PoolSlot> drained = new ArrayList<>();
        idleQueue.drainTo(drained);
        for (PoolSlot slot : drained) {
            try { replaceContainer(slot.name); } catch (Exception ignored) {}
        }
    }
}





