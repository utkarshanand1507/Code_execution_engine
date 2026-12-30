## Architecture

The Code Execution Engine is an asynchronous REST microservice built with **Spring Boot** and **Java**, designed to compile and execute untrusted **Python** and **Java** submissions inside isolated Docker sandboxes.

### High-Level Flow

1. **Ingestion & Queuing:** Clients submit code jobs over HTTP; Spring Boot enqueues tasks in **Redis** and dispatches them to worker thread pools.
2. **Pool Lease & Routing:** Workers lease containers from pre-warmed pools (Python and Java), preferring the Docker Engine API with automatic CLI fallback for local/Windows Docker setups.
3. **Sandboxed Execution:** Code runs inside hardened containers with per-job `/tmp` scratch cleanup, capturing execution output, real-time memory usage, and per-test-case metrics.
4. **Eviction & Recovery:** Containers are evicted and recreated on timeouts, OOM kills, or rotation thresholds so warm pools stay healthy across bursts.

### Key Components

| Layer | Responsibility |
| --- | --- |
| **REST & Queue Workers** | Accepts submissions, manages Redis queues, and bounds concurrency without thrashing |
| **Warm Container Pools** | Maintains pre-started Python and Java runners to cut cold-start latency |
| **Docker Transport (`DockerApiClient`)** | Engine API-first execution with CLI fallback across host environments |
| **Sandbox Controls** | Memory, PID, network, read-only filesystem, and timeout enforcement + `/tmp` cleanup |

### Performance & Scaling Notes

* **Local Baseline:** Verified on local Docker setups with tuned concurrency and clean post-burst recovery.
* **Target Profile:** Architected toward ~19 jobs/sec mixed-burst throughput via warm-pool reuse, Engine API routing, and backpressure tuning in daemon-backed production environments.


## Architecture
...
