package dev.relay;

import static dev.relay.Relay.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.Response;
import org.springframework.stereotype.Component;
import redis.clients.jedis.*;
import redis.clients.jedis.exceptions.JedisDataException;

@Component
class SemanticCache {
  private final JedisPool pool;
  private final String url = env("EMBED_URL", "http://localhost:8000");
  private final okhttp3.OkHttpClient client =
      HTTP.newBuilder()
          .retryOnConnectionFailure(true)
          .callTimeout(350, TimeUnit.MILLISECONDS)
          .build();
  private static final String INDEX = "relay_idx_v1";

  SemanticCache(JedisPool pool) {
    this.pool = pool;
  }

  @PostConstruct
  void init() {
    try (var j = pool.getResource()) {
      j.sendCommand(
          () -> bytes("FT.CREATE"),
          INDEX,
          "ON",
          "HASH",
          "PREFIX",
          "1",
          "vec:",
          "SCHEMA",
          "scope",
          "TAG",
          "embedding",
          "VECTOR",
          "HNSW",
          "6",
          "TYPE",
          "FLOAT32",
          "DIM",
          "384",
          "DISTANCE_METRIC",
          "COSINE");
    } catch (JedisDataException e) {
      if (!e.getMessage().contains("Index already exists")) throw e;
    }
  }

  private byte[] infer(String path, ObjectNode b) throws IOException {
    try (Response r = client.newCall(post(url + path, b).build()).execute()) {
      if (!r.isSuccessful()) throw new IOException("inference unavailable");
      return r.body().bytes();
    }
  }

  static String str(Object o) {
    return new String((byte[]) o, StandardCharsets.UTF_8);
  }

  record Lookup(
      ObjectNode value, String tier, byte[] vector, double score, boolean allowed, String source) {
    static Lookup miss() {
      return new Lookup(null, "MISS", null, 0, false, "");
    }
  }

  Lookup lookup(Plan p) throws IOException {
    if (!p.eligible()) return Lookup.miss();
    try (var j = pool.getResource()) {
      String found = j.get("l1:" + p.key());
      if (found != null)
        return new Lookup((ObjectNode) JSON.readTree(found), "L1", null, 1, true, p.key());
    }
    if (p.text().length() < 10) return Lookup.miss();
    var input = JSON.createObjectNode().put("text", p.text());
    byte[] v = infer("/embed", input);
    if (v.length != 1536) throw new IOException("wrong embedding size");
    // Scope is a digest covering tenant, system, model, parameters and schema.
    // Lookup the candidate again by key so expiry between SEARCH and HGET is a miss.
    try (var j = pool.getResource()) {
      var res =
          (List<?>)
              j.sendCommand(
                  () -> bytes("FT.SEARCH"),
                  bytes(INDEX),
                  bytes(
                      "(@scope:{"
                          + p.scope()
                          + "})=>[KNN 1 @embedding $v EF_RUNTIME 80 AS distance]"),
                  bytes("PARAMS"),
                  bytes("2"),
                  bytes("v"),
                  v,
                  bytes("RETURN"),
                  bytes("1"),
                  bytes("distance"),
                  bytes("DIALECT"),
                  bytes("2"));
      if (res.size() < 3 || res.get(2) == null) return new Lookup(null, "MISS", v, 0, false, "");
      String key = str(res.get(1));
      double score = 1 - Double.parseDouble(str(((List<?>) res.get(2)).get(1)));
      var fields = j.hmget(key, "scope", "source", "answer");
      if (!p.scope().equals(fields.get(0)) || fields.get(1) == null || fields.get(2) == null)
        return new Lookup(null, "MISS", v, 0, false, "");
      String source = fields.get(1);
      boolean allowed = Guard.safe(p.text(), source, p.policy().equals("aggressive"));
      if (allowed && score >= p.threshold() && p.policy().equals("strict"))
        allowed = Double.parseDouble(str(infer("/verify", input.put("other", source)))) >= 0.90;
      boolean hit = score >= p.threshold() && allowed;
      return new Lookup(
          hit ? (ObjectNode) JSON.readTree(fields.get(2)) : null,
          hit ? "L2" : "MISS",
          v,
          score,
          allowed,
          key.substring(4));
    }
  }

  void store(Plan p, byte[] vector, ObjectNode response) {
    String value = response.toString();
    if (!p.write() || bytes(value).length > 262144) return;
    try (var j = pool.getResource()) {
      var tx = j.multi();
      tx.setex("l1:" + p.key(), p.ttl(), value);
      if (vector != null) {
        byte[] key = bytes("vec:" + p.key());
        tx.hset(
            key,
            Map.of(
                bytes("scope"),
                bytes(p.scope()),
                bytes("source"),
                bytes(p.text()),
                bytes("answer"),
                bytes(value),
                bytes("embedding"),
                vector));
        tx.expire(key, p.ttl());
      }
      tx.exec();
    }
  }
}
