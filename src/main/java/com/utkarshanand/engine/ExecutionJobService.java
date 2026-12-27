package com.utkarshanand.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class ExecutionJobService {
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final String queueKey;
    private final long ttlSeconds;

    public ExecutionJobService(
            StringRedisTemplate redis,
            ObjectMapper mapper,
            @Value("${sandbox.queue-key:cee:queue}") String queueKey,
            @Value("${sandbox.job-ttl-seconds:3600}") long ttlSeconds) {
        this.redis = redis;
        this.mapper = mapper;
        this.queueKey = queueKey;
        this.ttlSeconds = ttlSeconds;
    }

    public String enqueue(ExecutionRequest request) throws Exception {
        String jobId = UUID.randomUUID().toString();
        saveStatus(ExecutionJobRecord.queued(jobId, request));
        redis.opsForList().leftPush(queueKey, jobId);
        return jobId;
    }

    public String popNextJobId(Duration timeout) {
        return redis.opsForList().rightPop(queueKey, timeout);
    }

    public Optional<ExecutionJobRecord> getStatus(String jobId) throws Exception {
        String raw = redis.opsForValue().get(key(jobId));
        if (raw == null) {
            return Optional.empty();
        }
        return Optional.of(mapper.readValue(raw, ExecutionJobRecord.class));
    }

    public void saveStatus(ExecutionJobRecord record) throws Exception {
        redis.opsForValue().set(
                key(record.jobId()),
                mapper.writeValueAsString(record),
                Duration.ofSeconds(ttlSeconds));
    }

    private String key(String jobId) {
        return "cee:job:" + jobId;
    }
}