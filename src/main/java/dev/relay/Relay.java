package dev.relay;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import okhttp3.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import redis.clients.jedis.*;

@SpringBootApplication
public class Relay {
  public static void main(String[] args) {
    SpringApplication.run(Relay.class, args);
  }

  static final ObjectMapper JSON =
      new ObjectMapper(
              JsonFactory.builder()
                  .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                  .streamReadConstraints(
                      StreamReadConstraints.builder()
                          .maxNestingDepth(50)
                          .maxNumberLength(64)
                          .maxStringLength(1_048_576)
                          .build())
                  .build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final OkHttpClient HTTP =
      new OkHttpClient.Builder()
          .connectTimeout(Duration.ofSeconds(2))
          .readTimeout(Duration.ofSeconds(20))
          .callTimeout(Duration.ofSeconds(120))
          .followRedirects(false)
          .followSslRedirects(false)
          .retryOnConnectionFailure(false)
          .build();

  static String env(String key, String fallback) {
    return System.getenv().getOrDefault(key, fallback);
  }

  static int setting(String key, int fallback) {
    int n = Integer.parseInt(env(key, "" + fallback));
    if (n < 1 || n > 1000000) throw new IllegalArgumentException(key);
    return n;
  }

  static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  static String sha(String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(s)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static Request.Builder post(String url, JsonNode body) {
    return new Request.Builder()
        .url(url)
        .post(RequestBody.create(body.toString(), MediaType.get("application/json")));
  }

  static ObjectNode error(String code) {
    var e = JSON.createObjectNode();
    e.putObject("error")
        .put("message", code.replace('_', ' '))
        .put("type", "gateway_error")
        .put("code", code);
    return e;
  }

  static class Problem extends RuntimeException {
    final int status;

    Problem(int status, String code) {
      super(code);
      this.status = status;
    }
  }

  @Bean(destroyMethod = "close")
  JedisPool pool() {
    var pool = new JedisPoolConfig();
    pool.setMaxTotal(64);
    pool.setMaxWait(Duration.ofMillis(500));
    var config =
        DefaultJedisClientConfig.builder().connectionTimeoutMillis(750).socketTimeoutMillis(1000);
    if (System.getenv("REDIS_PASSWORD") != null) config.password(System.getenv("REDIS_PASSWORD"));
    return new JedisPool(
        pool,
        new HostAndPort(env("REDIS_HOST", "localhost"), setting("REDIS_PORT", 6379)),
        config.build());
  }
}
