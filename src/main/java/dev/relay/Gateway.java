package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.*;
import java.io.*;
import java.util.Collections;
import org.springframework.web.bind.annotation.*;

@RestController
class Gateway {
  private final Budget budget;
  private final SemanticCache cache;
  private final Proxy proxy;
  private final Control control;
  private final MeterRegistry meters;

  Gateway(Budget budget, SemanticCache cache, Proxy proxy, Control control, MeterRegistry meters) {
    this.budget = budget;
    this.cache = cache;
    this.proxy = proxy;
    this.control = control;
    this.meters = meters;
  }

  @PostMapping(value = "/v1/chat/completions", consumes = "application/json")
  void chat(HttpServletRequest request, HttpServletResponse res) throws IOException {
    long start = System.nanoTime();
    Usage u = null;
    boolean slot = false, reserved = false;
    res.setHeader("Cache-Control", "no-store");
    res.setHeader("X-Accel-Buffering", "no");
    try {
      control.acquire();
      slot = true;
      if (Collections.list(request.getHeaders("Authorization")).size() != 1)
        throw new Problem(401, "invalid_api_key");
      var account = budget.authenticate(request.getHeader("Authorization"));
      byte[] input = request.getInputStream().readNBytes(262145);
      if (input.length > 262144) throw new Problem(413, "request_too_large");
      Plan plan =
          Plan.parse(
              JSON.readTree(input),
              account.tenant(),
              String.join(",", Collections.list(request.getHeaders("Cache-Control"))));
      u = new Usage(plan, account.tenant(), start);
      budget.reserve(account, u);
      reserved = true;
      res.setHeader("X-Request-Id", u.id.toString());
      var hit = SemanticCache.Lookup.miss();
      try {
        hit = cache.lookup(plan);
      } catch (Exception e) {
        meters.counter("relay.cache.errors", "operation", "read").increment();
        if (env("EVAL_MODE", "false").equals("true"))
          org.slf4j.LoggerFactory.getLogger(Gateway.class)
              .warn("Cache read failure {}", e.getClass().getSimpleName());
      }
      u.score = hit.score();
      u.tier = hit.tier();
      u.vector = hit.vector();
      res.setHeader("X-Gateway-Cache", u.tier);
      if (env("EVAL_MODE", "false").equals("true")) {
        res.setHeader("X-Eval-Score", "" + u.score);
        res.setHeader("X-Eval-Guard", "" + hit.allowed());
        res.setHeader("X-Eval-Source", hit.source());
        res.setHeader("X-Eval-Key", plan.key());
      }
      if (hit.value() != null) proxy.cached(res, u, hit.value());
      else proxy.dispatch(res, u);
    } catch (Exception ex) {
      var problem =
          ex instanceof Problem p
              ? p
              : ex instanceof JsonProcessingException
                  ? new Problem(400, "invalid_json")
                  : ex instanceof IOException
                      ? new Problem(502, "incomplete_response")
                      : new Problem(503, "gateway_unavailable");
      if (u != null) {
        u.status = problem.status;
        u.answer = null;
      }
      meters.counter("relay.errors", "code", problem.getMessage()).increment();
      if (!res.isCommitted()) {
        res.setStatus(problem.status);
        res.setContentType("application/json;charset=UTF-8");
        res.getOutputStream().write(bytes(error(problem.getMessage()).toString()));
        res.flushBuffer();
      } else if (u != null && u.plan.stream()) {
        Proxy.send(res, u, error("incomplete_stream").toString(), true);
      }
    } finally {
      if (reserved) control.finish(u);
      else if (slot) control.release();
    }
  }
}
