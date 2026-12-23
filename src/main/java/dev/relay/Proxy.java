package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import io.github.resilience4j.circuitbreaker.*;
import jakarta.servlet.http.HttpServletResponse;
import java.io.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import okhttp3.*;
import okio.BufferedSource;
import org.springframework.stereotype.Component;

@Component
class Proxy {
  static final int LIMIT = 1_048_576;
  private final int firstMs = setting("FIRST_TOKEN_MS", 5000);
  private final ScheduledExecutorService deadlines =
      Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
  private final CircuitBreaker[] circuits = {breaker("primary"), breaker("fallback")};

  private static CircuitBreaker breaker(String name) {
    return CircuitBreaker.of(
        name,
        CircuitBreakerConfig.custom()
            .slidingWindowSize(10)
            .minimumNumberOfCalls(10)
            .failureRateThreshold(100)
            .waitDurationInOpenState(Duration.ofSeconds(30))
            .permittedNumberOfCallsInHalfOpenState(1)
            .build());
  }

  static ObjectNode envelope(String id, String model, boolean stream) {
    return JSON.createObjectNode()
        .put("id", id)
        .put("model", model)
        .put("created", Instant.now().getEpochSecond())
        .put("object", stream ? "chat.completion.chunk" : "chat.completion");
  }

  static boolean cacheable(ObjectNode n) {
    return n != null
        && n.path("choices").size() == 1
        && n.at("/choices/0/finish_reason").asText().equals("stop")
        && n.at("/choices/0/message/content").isTextual()
        && !n.at("/choices/0/message/content").asText().isBlank()
        && !n.at("/choices/0/message").hasNonNull("tool_calls")
        && !n.at("/choices/0/message").hasNonNull("refusal")
        && !n.at("/choices/0/message").hasNonNull("function_call");
  }

  static void send(HttpServletResponse res, Usage u, String data, boolean sse) throws IOException {
    res.setContentType(sse ? "text/event-stream;charset=UTF-8" : "application/json;charset=UTF-8");
    res.getOutputStream().write(bytes(sse ? "data: " + data + "\n\n" : data));
    res.flushBuffer();
    u.first();
  }

  void cached(HttpServletResponse res, Usage u, ObjectNode value) throws IOException {
    u.provider = "cache";
    res.setHeader("X-Gateway-Provider", "cache");
    u.calculate(value.get("usage"), true);
    String id = "chatcmpl-" + u.id;
    value.put("id", id).put("created", Instant.now().getEpochSecond());
    if (!u.plan.stream()) {
      send(res, u, value.toString(), false);
      return;
    }
    var n = envelope(id, u.plan.model(), true);
    var choices = n.putArray("choices");
    var choice = choices.addObject().put("index", 0).putNull("finish_reason");
    choice
        .putObject("delta")
        .put("role", "assistant")
        .put("content", value.at("/choices/0/message/content").asText());
    send(res, u, n.toString(), true);
    choice.put("finish_reason", "stop").putObject("delta");
    send(res, u, n.toString(), true);
    if (u.plan.usage() && value.hasNonNull("usage")) {
      choices.removeAll();
      n.set("usage", value.get("usage"));
      send(res, u, n.toString(), true);
    }
    send(res, u, "[DONE]", true);
  }

  void dispatch(HttpServletResponse res, Usage u) throws IOException {
    for (int i = 0; i < 2; i++) {
      var breaker = circuits[i];
      boolean fallback = i == 1;
      String prefix = fallback ? "FALLBACK" : "PRIMARY";
      String url = env(prefix + "_URL", "");
      if (url.isBlank()) continue;
      String model = env(prefix + "_MODEL", Plan.BASE);
      Anthropic adapter =
          fallback && env("FALLBACK_FORMAT", "openai").equals("anthropic")
              ? new Anthropic(model)
              : null;
      var body =
          adapter == null ? u.plan.body().deepCopy().put("model", model) : adapter.request(u.plan);
      var builder = post(url, body);
      String secret = env(prefix + "_KEY", "");
      if (adapter != null)
        builder.header("x-api-key", secret).header("anthropic-version", "2023-06-01");
      else if (!secret.isEmpty()) builder.header("Authorization", "Bearer " + secret);
      if (!breaker.tryAcquirePermission()) continue;
      u.provider = fallback ? "fallback" : "primary";
      u.fallback = fallback;
      res.setHeader("X-Gateway-Provider", u.provider);
      long start = System.nanoTime();
      Call call = HTTP.newCall(builder.build());
      var timer = deadlines.schedule(call::cancel, firstMs, TimeUnit.MILLISECONDS);
      try (Response upstream = call.execute()) {
        if (!upstream.isSuccessful()) {
          int status = upstream.code();
          if (status == 429 || status >= 500 || status == 408) throw new Rejected();
          throw new Problem(status >= 400 && status < 500 ? status : 502, "upstream_rejected");
        }
        if (u.plan.stream()) stream(upstream.body().source(), res, u, timer, adapter);
        else {
          byte[] raw = upstream.body().byteStream().readNBytes(LIMIT + 1);
          if (raw.length > LIMIT) throw new IOException("response too large");
          JsonNode parsed = JSON.readTree(raw);
          if (adapter != null) parsed = adapter.convert(parsed, false);
          if (!(parsed instanceof ObjectNode value)
              || value.path("choices").size() != 1
              || !value.at("/choices/0/message").isObject()
              || !(value.at("/choices/0/message/content").isTextual()
                  || value.at("/choices/0/message/tool_calls").isArray()
                  || value.at("/choices/0/message/refusal").isTextual())
              || !value.at("/choices/0/finish_reason").isTextual()
              || value.has("error")) throw new IOException();
          timer.cancel(false);
          value.put("model", u.plan.model());
          u.calculate(value.get("usage"), false);
          send(res, u, value.toString(), false);
          if (cacheable(value)) u.answer = value;
        }
        breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return;
      } catch (Problem e) {
        breaker.releasePermission();
        throw e;
      } catch (IOException | RuntimeException ex) {
        breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, ex);
        if (!(ex instanceof Rejected) && u.cost == 0) u.uncertain += u.ceiling;
        if (res.isCommitted() || u.ttft > 0 || u.cost > 0)
          throw new IOException("stream interrupted");
        if (!fallback) {
          // A single retry, always on another route. Never wait out Retry-After here.
          long base = 5L << i;
          if (!(ex instanceof Rejected))
            LockSupport.parkNanos(
                TimeUnit.MILLISECONDS.toNanos(
                    ThreadLocalRandom.current().nextLong(base, base * 2)));
        }
      } finally {
        timer.cancel(false);
      }
    }
    throw new Problem(502, "upstream_unavailable");
  }

  private static final class Rejected extends IOException {}

  // Read one event at a time. No response-wide buffering before the first write.
  private void stream(
      BufferedSource src,
      HttpServletResponse res,
      Usage u,
      ScheduledFuture<?> timer,
      Anthropic adapter)
      throws IOException {
    var content = new StringBuilder();
    var event = new StringBuilder();
    String finish = null, id = null;
    JsonNode usage = null;
    boolean unsafe = false, started = false;
    String prelude = null;
    int total = 0;
    while (true) {
      String line = src.readUtf8LineStrict(LIMIT);
      total += line.length() + 1;
      if (total > 8 * LIMIT) throw new IOException("stream limit");
      if (!line.isEmpty()) {
        if (line.startsWith("data:")) {
          if (!event.isEmpty()) event.append('\n');
          event.append(line.substring(5).stripLeading());
        }
        continue;
      }
      if (event.isEmpty()) continue;
      String data = event.toString();
      event.setLength(0);
      if (data.equals("[DONE]")) {
        if (adapter != null) throw new IOException();
        break;
      }
      JsonNode raw = JSON.readTree(data);
      if (adapter != null) {
        raw = adapter.convert(raw, true);
        if (raw == null) break;
        if (raw.isEmpty()) continue;
      }
      if (!(raw instanceof ObjectNode n) || n.has("error") || !n.path("choices").isArray())
        throw new IOException();
      n.put("model", u.plan.model());
      if (n.hasNonNull("usage")) {
        usage = n.get("usage");
        if (!u.plan.usage()) n.remove("usage");
      }
      if (n.path("choices").isEmpty()) {
        if (usage == null || finish == null) throw new IOException();
        if (!u.plan.usage()) continue;
      } else {
        if (finish != null || n.path("choices").size() != 1 || !n.at("/choices/0/delta").isObject())
          throw new IOException();
        var choice = n.at("/choices/0");
        var delta = choice.path("delta");
        if (id == null) id = n.path("id").asText("chatcmpl-" + u.id);
        if (choice.hasNonNull("finish_reason")) finish = choice.get("finish_reason").asText();
        if (delta.hasNonNull("content") && !delta.get("content").isTextual())
          throw new IOException();
        if (delta.hasNonNull("tool_calls")
            || delta.hasNonNull("refusal")
            || delta.hasNonNull("function_call")) unsafe = true;
        if (delta.path("content").isTextual()) content.append(delta.get("content").asText());
        if (content.length() > LIMIT) throw new IOException();
      }
      if (!started) {
        // A role-only chunk is not a token. Retain at most one until dispatch is safe.
        if (content.isEmpty() && finish == null && !unsafe) {
          if (prelude == null) prelude = n.toString();
          continue;
        }
        timer.cancel(false);
        started = true;
        if (prelude != null) send(res, u, prelude, true);
      }
      send(res, u, n.toString(), true);
    }
    if (!started || finish == null || finish.isBlank()) throw new IOException("incomplete stream");
    u.calculate(usage, false);
    send(res, u, "[DONE]", true);
    if (!unsafe && finish.equals("stop") && !content.isEmpty()) {
      var answer = envelope(id, u.plan.model(), false);
      answer
          .putArray("choices")
          .addObject()
          .put("index", 0)
          .put("finish_reason", "stop")
          .putObject("message")
          .put("role", "assistant")
          .put("content", content.toString());
      if (usage != null) answer.set("usage", usage);
      u.answer = answer;
    }
  }
}
