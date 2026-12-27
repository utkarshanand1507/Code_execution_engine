package com.utkarshanand.engine;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ExecutionWorker {
    private final ExecutionJobService jobService;
    private final DockerExecutionService dockerService;
    private final Semaphore permits;
    private final ExecutorService loopExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService runExecutor = Executors.newCachedThreadPool();
    private volatile boolean running = true;

    public ExecutionWorker(
            ExecutionJobService jobService,
            DockerExecutionService dockerService,
            @Value("${sandbox.worker-concurrency:2}") int concurrency) {
        this.jobService = jobService;
        this.dockerService = dockerService;
        this.permits = new Semaphore(Math.max(1, concurrency));
    }

    @PostConstruct
    public void start() {
        loopExecutor.submit(this::pollLoop);
    }

    private void pollLoop() {
        while (running) {
            try {
                String jobId = jobService.popNextJobId(Duration.ofSeconds(2));
                if (jobId == null) {
                    continue;
                }

                permits.acquire();
                runExecutor.submit(() -> {
                    try {
                        ExecutionJobRecord current = jobService.getStatus(jobId).orElse(null);
                        if (current == null || current.request() == null) {
                            return;
                        }
                        jobService.saveStatus(current.running());
                        ExecutionResult result = dockerService.execute(current.request());
                        jobService.saveStatus(current.completed(result));
                    } catch (Exception e) {
                        try {
                            jobService.getStatus(jobId).ifPresent(r -> {
                                try {
                                    jobService.saveStatus(r.failed(e.getMessage()));
                                } catch (Exception ignored) {
                                }
                            });
                        } catch (Exception ignored) {
                        }
                    } finally {
                        permits.release();
                    }
                });
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
            }
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        loopExecutor.shutdownNow();
        runExecutor.shutdown();
        try {
            runExecutor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}