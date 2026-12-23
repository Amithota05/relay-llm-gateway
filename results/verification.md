# Local verification notes

All upstream responses and faults came from local fixtures. The model service ran both pinned ONNX models on CPU. The final test run used the Redis server and Search module from the Compose Redis Stack image. Services ran as native processes, with AOF and synchronous fsync enabled.

- Java 21 Maven package succeeded. Four JUnit methods passed, including 50,000 deterministic guard comparisons. The tests caught an unguarded named-place swap. The updated guard rejects the pair, including inflected enable and disable cases.
- The initial 0.93 calibration produced five false positives among 80 negatives. The final 0.96 route returned 33 correct paraphrases, seven misses, zero wrong-source hits and zero false positives across the 80 negatives.
- The official Python SDK verified live streaming, cached JSON and cached streaming. PostgreSQL rows and labeled Prometheus totals agreed for all three requests.
- The isolation suite verified authentication, key revocation, tenant and schema boundaries, application user scoping, strict re-ranking, TTL, bypass rules, RPM expiry, TPM limits, missing-state denial and ledger immutability. A missing model now returns HTTP 400. Unknown model aliases return 404.
- Truncation, malformed data, absent terminal marker and length termination could not populate either cache. The Toxiproxy reset after ten deltas produced an explicit SSE error with zero reusable entries.
- The 20-way budget run admitted five requests and rejected fifteen with budget_exceeded. The ledger and Redis agreed on 250,000 nano-USD against the 5,000,000 nano-USD limit. The conservative hold covers two attempts.
- An intermediate load test saw an unexpected semantic miss populate L1. The exact trigger was not established. Inference connections now allow safe connection retries, the HNSW search breadth was increased, and the benchmark freezes writes to keep one miss from changing later tiers. Unexpected tiers still fail the gate. The subsequent full run passed all load thresholds. See load.json.
- The 40% hit savings and the 60% hit load scenarios are separate experiments. The samples have fixed token sizes. Savings represent estimated avoided charges.
- Docker Compose startup and GitHub-hosted execution were unavailable. The Compose CLI accepted the default, monitoring and test configurations. No live model provider or third-party account was used.
