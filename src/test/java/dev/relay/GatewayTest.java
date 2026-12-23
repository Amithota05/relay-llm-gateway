package dev.relay;

import static dev.relay.Relay.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.Test;

class GatewayTest {
  ObjectNode base(String text) {
    var b = JSON.createObjectNode().put("model", Plan.BASE).put("temperature", 0.1);
    b.putArray("messages").addObject().put("role", "user").put("content", text);
    return b;
  }

  Plan plan(ObjectNode b) {
    return Plan.parse(b, "tenant", "");
  }

  @Test
  void controls() {
    var b = base("What is the refund policy?");
    assertTrue(plan(b).eligible());
    assertFalse(plan(b.deepCopy().put("temperature", 0.31)).eligible());
    var tools = b.deepCopy();
    tools.putArray("tools");
    assertFalse(plan(tools).eligible());
    assertFalse(plan(base("Now make it shorter")).eligible());
    assertFalse(Plan.parse(b, "tenant", "public, NO-CACHE").eligible());
    assertFalse(Plan.parse(b, "tenant", "no-store").eligible());
    assertFalse(Plan.parse(b, "tenant", "only-lookup").write());
    assertFalse(plan(b.deepCopy().without("temperature")).eligible());
    assertEquals(plan(b).key(), plan(base("  What   is the refund policy? ")).key());
    assertNotEquals(plan(b).key(), plan(base("What is the\nrefund policy?")).key());
    var multi = b.deepCopy();
    multi.withArray("messages").addObject().put("role", "user").put("content", "and why?");
    assertFalse(plan(multi).eligible());
    assertNotEquals(plan(b).scope(), Plan.parse(b, "other", "").scope());
    assertNotEquals(
        plan(b).scope(), plan(b.deepCopy().put("model", Plan.BASE + "-strict")).scope());
    assertNotEquals(plan(b).scope(), plan(b.deepCopy().put("user", "other")).scope());
    assertNotEquals(plan(b).scope(), plan(b.deepCopy().put("max_tokens", 25)).scope());
    var schema = b.deepCopy();
    schema.putObject("response_format").put("type", "json_object");
    assertNotEquals(plan(b).scope(), plan(schema).scope());
    assertThrows(Problem.class, () -> plan(b.deepCopy().put("n", 3)));
    assertThrows(Problem.class, () -> plan(b.deepCopy().put("max_tokens", -1)));
    assertThrows(
        Problem.class,
        () -> plan(b.deepCopy().put("max_tokens", 2).put("max_completion_tokens", 3)));
    assertThrows(Exception.class, () -> JSON.readTree("{\"n\":1,\"n\":2}"));
  }

  @Test
  void syntheticPairs() {
    Random r = new Random(271828);
    String[][] flip = {
      {"enable", "disable"},
      {"add", "delete"},
      {"before", "after"},
      {"accept", "reject"},
      {"grant", "revoke"},
      {"include", "exclude"},
      {"allow", "deny"},
      {"on", "off"},
      {"with", "without"},
      {"can", "cannot"},
      {"should", "shouldn't"},
      {"lock", "unlock"},
      {"is", "is not"}
    };
    for (int i = 0; i < 10000; i++) {
      int a = r.nextInt(999999), b = a + 1;
      String[] action = flip[i % flip.length];
      String q = "Can you " + action[0] + " account Alex for $" + a + " with v" + a + ".3?";
      assertFalse(Guard.safe(q, q.replace("$" + a, "$" + b), false));
      assertFalse(Guard.safe(q, q.replace("v" + a, "v" + b), false));
      assertFalse(Guard.safe(q, q.replace("Alex", "Bob"), false));
      assertFalse(Guard.safe(q, q.replace(" " + action[0] + " ", " " + action[1] + " "), false), q);
      assertTrue(Guard.safe(q, q.replace("Can you", "Could you"), false));
    }
  }

  @Test
  void precision() {
    for (String[] pair :
        new String[][] {
          {"Plan A", "Plan B"},
          {"2025-01-21", "2025-01-22"},
          {"$20", "€20"},
          {"USD 50", "USD 500"},
          {"a@example.com", "b@example.com"},
          {"3.11", "3.12"},
          {"Pro", "Enterprise"},
          {"-7%", "+7%"},
          {"Monday", "Tuesday"},
          {"c697e0e1-0000-4d87-8999-3e38874cf117", "c697e0e1-0000-4d87-8999-3e38874cf118"},
          {"transfer 10 to 20", "transfer 20 to 10"},
          {"I cannot", "I can"},
          {"France", "Spain"},
          {"enabled", "disabled"},
          {"May 5", "May 6"}
        })
      assertFalse(
          Guard.safe("Information about " + pair[0], "Information about " + pair[1], false),
          Arrays.toString(pair));
  }

  @Test
  void responses() throws Exception {
    var a = new Anthropic("claude-test");
    assertEquals("claude-test", a.request(plan(base("hi"))).get("model").asText());
    var n =
        a.convert(
            JSON.readTree(
                """
{"id":"abc","content":[{"text":"hey"}],"stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":3}}
"""),
            false);
    assertTrue(Proxy.cacheable(n));
    assertEquals(5, n.at("/usage/total_tokens").asInt());
    ((ObjectNode) n.at("/choices/0")).put("finish_reason", "length");
    assertFalse(Proxy.cacheable(n));
    a.convert(
        JSON.readTree(
            """
            {"type":"message_start","message":{"id":"msg","usage":{"input_tokens":4}}}
            """),
        true);
    var delta =
        a.convert(
            JSON.readTree(
                """
                {"type":"content_block_delta","delta":{"text":"hello"}}
                """),
            true);
    assertEquals("hello", delta.at("/choices/0/delta/content").asText());
    var end =
        a.convert(
            JSON.readTree(
                """
{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}
"""),
            true);
    assertEquals(7, end.at("/usage/total_tokens").asInt());
  }
}
