package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.regex.Pattern;

record Plan(
    ObjectNode body,
    String model,
    boolean stream,
    boolean usage,
    boolean eligible,
    boolean write,
    String text,
    String scope,
    String key,
    String policy,
    double threshold,
    int ttl,
    int maxTokens,
    int promptBound) {
  static final String ROUTE =
      sha(
          List.of(
                  env("PRIMARY_URL", ""),
                  env("FALLBACK_URL", ""),
                  env("PRIMARY_MODEL", ""),
                  env("FALLBACK_MODEL", ""),
                  env("FALLBACK_FORMAT", ""),
                  env("CACHE_VERSION", "1"))
              .toString());
  static final String BASE = env("PUBLIC_MODEL", "gpt-4o-mini");
  static final double BALANCED = Double.parseDouble(env("BALANCED_THRESHOLD", "0.96"));
  static final Pattern FOLLOW =
      Pattern.compile(
          "(?i)^(now\\b|continue\\b|and\\b|what about\\b|why[?"
              + " ]*$|again\\b|(?:make|rewrite|summarize|translate|explain|shorten)"
              + " (?:it|this|that)\\b|do (?:it|that)\\b|more details\\b).*",
          Pattern.DOTALL);
  static final Set<String> ALLOWED =
      Set.of(
          "messages",
          "model",
          "temperature",
          "top_p",
          "max_tokens",
          "max_completion_tokens",
          "stream",
          "stream_options",
          "n",
          "stop",
          "frequency_penalty",
          "presence_penalty",
          "seed",
          "response_format",
          "tools",
          "tool_choice",
          "parallel_tool_calls",
          "user",
          "logprobs",
          "top_logprobs",
          "logit_bias",
          "store",
          "metadata");

  static void check(boolean ok) {
    if (!ok) throw new Problem(400, "invalid_request");
  }

  static JsonNode sorted(JsonNode n) {
    if (n.isObject()) {
      var out = JSON.createObjectNode();
      var names = new TreeSet<String>();
      n.fieldNames().forEachRemaining(names::add);
      names.forEach(k -> out.set(k, sorted(n.get(k))));
      return out;
    }
    if (n.isArray()) {
      var arr = JSON.createArrayNode();
      n.forEach(x -> arr.add(sorted(x)));
      return arr;
    }
    return n;
  }

  static void finite(JsonNode n) {
    if (n.isFloatingPointNumber()) check(Double.isFinite(n.doubleValue()));
    if (n.isContainerNode()) n.forEach(Plan::finite);
  }

  static Plan parse(JsonNode raw, String tenant, String control) {
    check(raw instanceof ObjectNode);
    finite(raw);
    ObjectNode b = ((ObjectNode) raw).deepCopy();
    b.fieldNames()
        .forEachRemaining(
            k -> {
              if (!ALLOWED.contains(k)) throw new Problem(400, "unsupported_parameter");
            });
    String model = b.path("model").asText();
    check(b.path("model").isTextual() && !model.isBlank());
    String policy =
        model.equals(BASE)
            ? "balanced"
            : model.equals(BASE + "-strict")
                ? "strict"
                : model.equals(BASE + "-faq") ? "aggressive" : "";
    if (policy.isEmpty()) throw new Problem(404, "model_not_found");
    double threshold =
        switch (policy) {
          case "strict" -> 0.97;
          case "aggressive" -> 0.89;
          default -> BALANCED;
        };
    if (!(threshold >= 0.8 && threshold <= 1)) throw new IllegalStateException("Invalid threshold");
    var messages = b.path("messages");
    check(messages.isArray() && !messages.isEmpty() && messages.size() <= 128);
    for (JsonNode m : messages) {
      check(
          Set.of("system", "developer", "user", "assistant", "tool")
              .contains(m.path("role").asText()));
      check(
          m.path("content").isTextual()
              || (m.path("role").asText().equals("assistant") && m.path("tool_calls").isArray()));
      m.fieldNames()
          .forEachRemaining(
              k ->
                  check(
                      Set.of("role", "content", "name", "tool_calls", "tool_call_id").contains(k)));
    }
    check(!b.has("stream") || b.get("stream").isBoolean());
    check(
        !b.has("n")
            || (b.get("n").isIntegralNumber()
                && b.get("n").canConvertToInt()
                && b.get("n").asLong() == 1));
    check(!(b.has("max_tokens") && b.has("max_completion_tokens")));
    String cap = b.has("max_completion_tokens") ? "max_completion_tokens" : "max_tokens";
    if (!b.has(cap)) b.put(cap, 512);
    check(b.get(cap).isIntegralNumber() && b.get(cap).canConvertToInt());
    int max = b.get(cap).intValue();
    check(max > 0 && max <= 16384);
    check(!b.has("temperature") || b.get("temperature").isNumber());
    double temp = b.path("temperature").asDouble(1);
    check(temp >= 0 && temp <= 2);
    boolean stream = b.path("stream").asBoolean();
    check(
        !b.has("stream_options")
            || (stream
                && b.path("stream_options").isObject()
                && b.path("stream_options").size() == 1
                && b.at("/stream_options/include_usage").isBoolean()));
    boolean usage = b.at("/stream_options/include_usage").asBoolean();
    if (stream) b.putObject("stream_options").put("include_usage", true);
    var last = messages.get(messages.size() - 1);
    String text = last.path("content").asText("").strip();
    check(!last.path("role").asText().equals("user") || !text.isBlank());
    boolean single =
        last.path("role").asText().equals("user")
            && last.size() == 2
            && (messages.size() == 1
                || (messages.size() == 2
                    && Set.of("system", "developer")
                        .contains(messages.get(0).path("role").asText())));
    String cc = control.toLowerCase(Locale.ROOT);
    check(!b.has("response_format") || b.path("response_format").isObject());
    check(!b.has("tools") || b.path("tools").isArray());
    boolean eligible =
        single
            && !text.isBlank()
            && text.length() <= 4096
            && !FOLLOW.matcher(text).matches()
            && temp <= 0.3
            && Collections.disjoint(
                b.properties().stream().map(entry -> entry.getKey()).toList(),
                List.of(
                    "tools",
                    "tool_choice",
                    "parallel_tool_calls",
                    "store",
                    "logprobs",
                    "top_logprobs"))
            && !cc.contains("no-cache")
            && !cc.contains("no-store");
    // Preserve meaningful indentation in multiline/code prompts.
    if (!text.contains("\n") && !text.contains("`") && !text.contains("\""))
      text = text.replaceAll("[ \\t]+", " ");
    var params = b.deepCopy();
    params.remove(List.of("messages", "stream", "stream_options", "response_format"));
    String sys = messages.size() > 1 ? sha(sorted(messages.get(0)).toString()) : sha("");
    String fmt = sha(sorted(b.path("response_format")).toString());
    String scope =
        sha(tenant + "|" + policy + "|" + sys + "|" + fmt + "|" + sorted(params) + "|" + ROUTE);
    int ttl =
        switch (policy) {
          case "strict" -> 60;
          case "aggressive" -> 3600;
          default -> 600;
        };
    int bound = bytes(b.toString()).length + 32 * messages.size() + 128;
    return new Plan(
        b,
        model,
        stream,
        usage,
        eligible,
        eligible && !cc.contains("only-lookup"),
        text,
        scope,
        sha(scope + "|" + text),
        policy,
        threshold,
        ttl,
        max,
        bound);
  }
}
