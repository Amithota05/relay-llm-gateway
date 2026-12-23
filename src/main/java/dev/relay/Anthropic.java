package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/** Native Messages API adapter for plain text. Reject lossy translations. */
final class Anthropic {
  private String id;
  private int input;
  private final String model;

  Anthropic(String model) {
    this.model = model;
  }

  ObjectNode request(Plan p) {
    var b = p.body();
    for (String key :
        java.util.List.of(
            "tools",
            "response_format",
            "seed",
            "frequency_penalty",
            "presence_penalty",
            "logprobs",
            "top_logprobs",
            "tool_choice",
            "parallel_tool_calls",
            "logit_bias",
            "store",
            "metadata",
            "user")) if (b.has(key)) throw new Problem(502, "fallback_unsupported");
    var q =
        JSON.createObjectNode()
            .put("model", model)
            .put("max_tokens", p.maxTokens())
            .put("stream", p.stream());
    for (String key : java.util.List.of("temperature", "top_p"))
      if (b.has(key)) q.set(key, b.get(key));
    if (b.has("stop")) {
      if (b.get("stop").isArray()) q.set("stop_sequences", b.get("stop"));
      else q.putArray("stop_sequences").add(b.get("stop"));
    }
    var messages = q.putArray("messages");
    for (var msg : b.get("messages")) {
      if (msg.size() != 2) throw new Problem(502, "fallback_unsupported");
      switch (msg.path("role").asText()) {
        case "system", "developer" -> {
          if (!messages.isEmpty() || q.has("system"))
            throw new Problem(502, "fallback_unsupported");
          q.set("system", msg.get("content"));
        }
        case "user", "assistant" -> messages.add(msg);
        default -> throw new Problem(502, "fallback_unsupported");
      }
    }
    return q;
  }

  private String finish(JsonNode n) {
    return switch (n.asText()) {
      case "end_turn", "stop_sequence" -> "stop";
      case "max_tokens" -> "length";
      default -> "content_filter";
    };
  }

  private void usage(ObjectNode n, int out) {
    if (input >= 0 && out >= 0)
      n.putObject("usage")
          .put("prompt_tokens", input)
          .put("completion_tokens", out)
          .put("total_tokens", input + out);
  }

  ObjectNode convert(JsonNode b, boolean stream) throws IOException {
    String type = b.path("type").asText();
    if (type.equals("error")) throw new IOException();
    if (stream && type.equals("message_stop")) return null;
    if (stream && type.equals("message_start")) {
      id = b.at("/message/id").asText();
      input = b.at("/message/usage/input_tokens").asInt(-1);
    }
    if (!stream) {
      id = b.path("id").asText();
      input = b.at("/usage/input_tokens").asInt(-1);
    }
    var n = Proxy.envelope(id, model, stream);
    var c = n.putArray("choices").addObject().put("index", 0).putNull("finish_reason");
    if (!stream) {
      if (!b.path("content").isArray()
          || b.path("content").isEmpty()
          || !b.hasNonNull("stop_reason")) throw new IOException();
      var text = new StringBuilder();
      for (var block : b.get("content")) {
        if (!block.path("text").isTextual()) throw new IOException();
        text.append(block.get("text").asText());
      }
      c.putObject("message").put("role", "assistant").put("content", text.toString());
      c.put("finish_reason", finish(b.get("stop_reason")));
      usage(n, b.at("/usage/output_tokens").asInt(-1));
    } else {
      var delta = c.putObject("delta");
      switch (type) {
        case "message_start" -> delta.put("role", "assistant");
        case "content_block_delta" -> {
          if (!b.at("/delta/text").isTextual()) throw new IOException();
          delta.put("content", b.at("/delta/text").asText());
        }
        case "message_delta" -> {
          c.put("finish_reason", finish(b.at("/delta/stop_reason")));
          usage(n, b.at("/usage/output_tokens").asInt(-1));
        }
        default -> {
          return JSON.createObjectNode();
        }
      }
    }
    return n;
  }
}
