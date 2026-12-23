package dev.relay;

import static dev.relay.Relay.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import redis.clients.jedis.JedisPool;

@Component
class Budget {
  record Account(String tenant, long cap, int rpm, int tpm, boolean initialized, String keyHash) {}

  private final JdbcTemplate db;
  private final JedisPool pool;
  private final TransactionTemplate tx;
  private final String reserve, settle;

  Budget(JdbcTemplate db, JedisPool pool, TransactionTemplate tx) throws IOException {
    this.db = db;
    this.pool = pool;
    this.tx = tx;
    reserve =
        new ClassPathResource("reserve.lua")
            .getContentAsString(java.util.Objects.requireNonNull(StandardCharsets.UTF_8));
    settle =
        new ClassPathResource("settle.lua")
            .getContentAsString(java.util.Objects.requireNonNull(StandardCharsets.UTF_8));
    String key = env("BOOTSTRAP_KEY", "");
    boolean paid = !env("PRIMARY_KEY", "").isBlank() || !env("FALLBACK_KEY", "").isBlank();
    if (paid) {
      String demo = "sk-local-development-only";
      if (key.equals(demo)
          || Boolean.TRUE.equals(
              db.queryForObject(
                  "SELECT EXISTS(SELECT 1 FROM virtual_keys WHERE digest=? AND enabled)",
                  Boolean.class,
                  sha(demo))))
        throw new IllegalStateException(
            "Use a fresh database and a private bootstrap key before enabling a paid provider");
      for (String role : List.of("PRIMARY", "FALLBACK")) {
        String url = env(role + "_URL", "");
        if (!url.isBlank() && !url.startsWith("https://"))
          throw new IllegalStateException(
              "Configure HTTPS provider URLs or disable the unused fallback");
      }
    }
    if (!key.isEmpty()) {
      if (key.length() < 20 || key.length() > 513 || !key.matches("[!-~]+"))
        throw new IllegalArgumentException("Invalid BOOTSTRAP_KEY length or characters");
      tx.executeWithoutResult(
          status -> {
            db.update(
                "INSERT INTO tenants(id,cap_nano,rpm,tpm) VALUES('demo',100000000000,10000,50000000)"
                    + " ON CONFLICT DO NOTHING");
            if (!Boolean.TRUE.equals(
                db.queryForObject("SELECT relay_bootstrap(?)", Boolean.class, sha(key))))
              throw new IllegalStateException(
                  "Bootstrap key mismatch, expired or revoked. Check configuration or rotate explicitly.");
          });
    }
  }

  Account authenticate(String auth) {
    if (auth == null || !auth.startsWith("Bearer ") || auth.length() > 520)
      throw new Problem(401, "invalid_api_key");
    String keyHash = sha(auth.substring(7));
    var rows =
        db.query(
            """
            SELECT id,cap_nano,rpm,tpm,initialized,
              last_used_at IS NULL OR last_used_at < statement_timestamp() - interval '1 minute'
            FROM tenants JOIN virtual_keys ON id=tenant_id
            WHERE digest=? AND enabled AND revoked_at IS NULL
              AND (expires_at IS NULL OR expires_at > statement_timestamp())
            """,
            (r, i) ->
                new Account(
                    r.getString(1), r.getLong(2), r.getInt(3), r.getInt(4), r.getBoolean(5),
                    r.getBoolean(6) ? keyHash : null),
            keyHash);
    if (rows.isEmpty()) throw new Problem(401, "invalid_api_key");
    return rows.getFirst();
  }

  private List<String> keys(String tenant) {
    String prefix = "budget:{" + tenant + "}:";
    return List.of(
        prefix + "total", prefix + "time", prefix + "tokens", prefix + "sum", prefix + "holds");
  }

  void reserve(Account a, Usage u) {
    u.keyHash = a.keyHash();
    var k = keys(a.tenant());
    if (!a.initialized())
      tx.executeWithoutResult(
          status -> {
            if (Boolean.TRUE.equals(
                db.queryForObject(
                    "SELECT initialized FROM tenants WHERE id=? FOR UPDATE",
                    Boolean.class,
                    a.tenant()))) return;
            var total =
                db.queryForObject(
                    "SELECT coalesce(sum(cost_nano),0) FROM ledger WHERE tenant_id=?",
                    Long.class,
                    a.tenant());
            try (var j = pool.getResource()) {
              j.setnx(k.getFirst(), String.valueOf(total));
            }
            db.update("UPDATE tenants SET initialized=true WHERE id=?", a.tenant());
          });
    try (var j = pool.getResource()) {
      String result =
          (String)
              j.eval(
                  reserve,
                  k,
                  List.of(
                      u.id.toString(),
                      "" + (2 * u.ceiling),
                      "" + a.cap(),
                      "" + (u.plan.promptBound() + u.plan.maxTokens()),
                      "" + a.rpm(),
                      "" + a.tpm()));
      if (!result.equals("ok"))
        throw new Problem(result.equals("state_missing") ? 503 : 429, result);
    }
  }

  void reconcile(Usage u) {
    db.update(
        """
        INSERT INTO ledger(request_id,tenant_id,cache_tier,provider,fallback,tokens_in,tokens_out,
        cost_nano,saved_nano,estimated,status,ttft_ms,latency_ms)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(request_id) DO NOTHING
        """,
        u.id,
        u.tenant,
        u.tier,
        u.provider,
        u.fallback,
        u.in,
        u.out,
        u.cost,
        u.saved,
        u.estimated,
        u.status,
        u.ttft,
        u.latency);
    try (var j = pool.getResource()) {
      j.eval(settle, keys(u.tenant), List.of(u.id.toString(), "" + u.cost, "" + (u.in + u.out)));
    }
    if (u.keyHash == null) return;
    // Best-effort metadata after settlement. Never retry billing for a timestamp.
    try {
      db.update(
          """
          UPDATE virtual_keys SET last_used_at=statement_timestamp()
          WHERE digest=? AND tenant_id=? AND enabled AND revoked_at IS NULL
            AND (last_used_at IS NULL OR last_used_at < statement_timestamp() - interval '1 minute')
          """,
          u.keyHash, u.tenant);
    } catch (org.springframework.dao.DataAccessException ignored) {
      org.slf4j.LoggerFactory.getLogger(Budget.class).warn("Key usage timestamp update skipped");
    }
  }
}
