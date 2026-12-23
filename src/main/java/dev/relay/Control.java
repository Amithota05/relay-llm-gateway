package dev.relay;

import static dev.relay.Relay.*;

import io.micrometer.core.instrument.*;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
class Control {
  private static final Logger LOG = LoggerFactory.getLogger(Control.class);
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final Semaphore permits = new Semaphore(1024);
  private final SemanticCache cache;
  private final Budget budget;
  private final MeterRegistry metrics;
  private final SdkTracerProvider traces;

  Control(SemanticCache cache, Budget budget, MeterRegistry metrics) {
    this.cache = cache;
    this.budget = budget;
    this.metrics = metrics;
    var builder = SdkTracerProvider.builder();
    String endpoint = env("OTLP_TRACES_URL", "");
    if (!endpoint.isBlank())
      builder.addSpanProcessor(
          BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder().setEndpoint(endpoint).build())
              .build());
    traces = builder.build();
  }

  void acquire() {
    if (!permits.tryAcquire()) throw new Problem(503, "gateway_busy");
  }

  void release() {
    permits.release();
  }

  void finish(Usage u) {
    u.latency = u.elapsed();
    if (u.uncertain > 0) {
      u.cost += u.uncertain;
      u.estimated = true;
    }
    workers.submit(
        () -> {
          try {
            for (int i = 0; i < 5; i++) {
              try {
                budget.reconcile(u);
                break;
              } catch (Exception e) {
                if (i == 4) {
                  LOG.error("Unreconciled reservation {}", u.id);
                  metrics.counter("relay.reconciliation.errors").increment();
                } else Thread.sleep(50L << i);
              }
            }
            observe(u);
            if (u.status == 200 && u.answer != null && u.plan.write()) {
              try {
                cache.store(u.plan, u.vector, u.answer);
              } catch (Exception ex) {
                metrics.counter("relay.cache.errors", "operation", "write").increment();
              }
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          } catch (Exception e) {
            LOG.error("Control task failed for {} ({})", u.id, e.getClass().getSimpleName());
          } finally {
            release();
          }
        });
  }

  private void observe(Usage u) {
    var tags = Tags.of("cache_tier", u.tier, "provider", u.provider, "tenant_id", u.tenant);
    metrics.counter("relay.requests", tags.and("status", "" + u.status)).increment();
    metrics.counter("relay.tokens.in", tags).increment(u.in);
    metrics.counter("relay.tokens.out", tags).increment(u.out);
    metrics.counter("relay.cost.usd", tags).increment(u.cost / 1e9);
    metrics.counter("relay.saved.usd", tags).increment(u.saved / 1e9);
    if (u.fallback) metrics.counter("relay.fallback").increment();
    metrics.timer("relay.latency", tags).record((long) (u.latency * 1e6), TimeUnit.NANOSECONDS);
    metrics.timer("relay.ttft", tags).record((long) (u.ttft * 1e6), TimeUnit.NANOSECONDS);
    Span span =
        traces
            .get("relay")
            .spanBuilder("chat.completions")
            .setStartTimestamp(java.time.Instant.now().minusNanos((long) (u.elapsed() * 1e6)))
            .startSpan();
    span.setAttribute("tenant_id", u.tenant)
        .setAttribute("request_id", u.id.toString())
        .setAttribute("cache.tier", u.tier)
        .setAttribute("cache.similarity", u.score)
        .setAttribute("provider.used", u.provider)
        .setAttribute("fallback.triggered", u.fallback)
        .setAttribute("ttft.ms", u.ttft)
        .setAttribute("cost.usd", u.cost / 1e9)
        .setAttribute("tokens_in", u.in)
        .setAttribute("tokens_out", u.out);
    if (u.status >= 400) span.setStatus(StatusCode.ERROR);
    span.end();
  }

  @PreDestroy
  void close() {
    workers.close();
    traces.close();
  }
}
