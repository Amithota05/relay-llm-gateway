package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;

final class Usage {
  static final int INPUT = setting("INPUT_NANO", 1000), OUTPUT = setting("OUTPUT_NANO", 2000);
  final UUID id = UUID.randomUUID();
  final long start;
  final Plan plan;
  final String tenant;
  String keyHash;
  final long ceiling;
  String provider = "none", tier = "MISS";
  long in, out, cost, saved, uncertain;
  double score, ttft, latency;
  boolean fallback, estimated;
  int status = 200;
  ObjectNode answer;
  byte[] vector;

  Usage(Plan p, String tenant, long start) {
    this.start = start;
    this.tenant = tenant;
    this.plan = p;
    ceiling = (long) p.promptBound() * INPUT + (long) p.maxTokens() * OUTPUT;
  }

  double elapsed() {
    return (System.nanoTime() - start) / 1e6;
  }

  void first() {
    if (ttft == 0) ttft = elapsed();
  }

  void calculate(JsonNode u, boolean hit) {
    if (u != null
        && u.path("prompt_tokens").isIntegralNumber()
        && u.path("completion_tokens").isIntegralNumber()
        && u.get("prompt_tokens").canConvertToInt()
        && u.get("completion_tokens").canConvertToInt()
        && u.get("prompt_tokens").asInt() >= 0
        && u.get("completion_tokens").asInt() >= 0) {
      in = u.get("prompt_tokens").asInt();
      out = u.get("completion_tokens").asInt();
    } else {
      in = plan.promptBound();
      out = plan.maxTokens();
      estimated = true;
    }
    long amount = in * INPUT + out * OUTPUT;
    if (hit) saved = amount;
    else cost = amount;
  }
}
