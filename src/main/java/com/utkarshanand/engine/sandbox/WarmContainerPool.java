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
public class WarmContainerPool {

    public static final class Lease implements AutoCloseable {
        public final String containerName;
        public final String jobDir;
        private final WarmContainerPool pool;
        private boolean poisoned = false;
        private boolean closed = false;

        private Lease(WarmContainerPool pool, String containerName, String jobDir) {
            this.pool = pool;
            this.containerName = containerName;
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

    private final boolean enabled;
    private final String image;
    private final int poolSize;
    private final int maxJobsPerContainer;
    private final BlockingQueue<PoolSlot> idleQueue;
    private final AtomicInteger seq = new AtomicInteger(0);

    private static final class PoolSlot {
        final String name;
        int jobsRun;
        PoolSlot(String name) { this.name = name; }
    }

    public WarmContainerPool(
            @Value("${sandbox.pool.enabled:true}") boolean enabled,
            @Value("${sandbox.pool.image:python:3.12-alpine}") String image,
            @Value("${sandbox.pool.size:2}") int poolSize,
            @Value("${sandbox.pool.max-jobs-per-container:75}") int maxJobsPerContainer) {
        this.enabled = enabled;
        this.image = image;
        this.poolSize = Math.max(1, poolSize);
        this.maxJobsPerContainer = Math.max(1, maxJobsPerContainer);
        this.idleQueue = new ArrayBlockingQueue<>(this.poolSize);
    }

    @PostConstruct
    public void warmUp() throws IOException, InterruptedException {
        if (!enabled) return;
        for (int i = 0; i < poolSize; i++) {
            idleQueue.put(createHardenedContainer());
        }
    }

    public Lease acquire(Duration timeout) throws InterruptedException, IOException {
        PoolSlot slot = idleQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (slot == null) {
            throw new IOException("Timed out waiting for warm sandbox container");
        }
        String jobDir = "/tmp/job-" + UUID.randomUUID().toString().replace("-", "");
        runExec(slot.name, List.of("sh", "-c", "mkdir -p " + jobDir + " && chmod 700 " + jobDir));
        return new Lease(this, slot.name, jobDir);
    }

    public ExecResult execInLease(Lease lease, String pythonCode, int timeoutSeconds)
            throws IOException, InterruptedException {
        String scriptPath = lease.jobDir + "/main.py";
        String writeCmd = "cat <<'PYEOF' > " + scriptPath + "\n" + pythonCode + "\nPYEOF";
        runExec(lease.containerName, List.of("sh", "-c", writeCmd));

        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("exec");
        cmd.add("-w");
        cmd.add(lease.jobDir);
        cmd.add(lease.containerName);
        cmd.add("timeout");
        cmd.add(String.valueOf(timeoutSeconds));
        cmd.add("python3");
        cmd.add(scriptPath);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        long start = System.nanoTime();
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes());
        int exitCode = p.waitFor();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        if (exitCode == 124) {
            lease.markPoisoned();
            return new ExecResult(-1, output, elapsedMs, true);
        }
        if (exitCode == 137) {
            lease.markPoisoned();
        }
        return new ExecResult(exitCode, output, elapsedMs, false);
    }

    private void release(Lease lease) {
        PoolSlot slot = new PoolSlot(lease.containerName);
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
        String name = "cee-pool-" + seq.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 6);
        List<String> cmd = List.of(
            "docker", "run", "-d", "--rm",
            "--name", name,
            "--network=none",
            "--memory=256m",
            "--memory-swap=256m",
            "--pids-limit=64",
            "--read-only",
            "--cap-drop=ALL",
            "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m",
            image,
            "sh", "-c", "trap 'exit 0' TERM INT; while true; do sleep 3600; done"
        );
        Process p = new ProcessBuilder(cmd).inheritIO().start();
        int code = p.waitFor();
        if (code != 0) {
            throw new IOException("Failed to start warm container, exit=" + code);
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

    public record ExecResult(int exitCode, String output, long elapsedMs, boolean timedOut) {}
}
