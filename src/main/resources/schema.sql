CREATE TABLE IF NOT EXISTS tenants(
 id text PRIMARY KEY CHECK(id ~ '^[A-Za-z0-9_]{1,48}$'),
 cap_nano bigint NOT NULL CHECK(cap_nano BETWEEN 0 AND 9000000000000000),
 rpm integer NOT NULL CHECK(rpm BETWEEN 1 AND 100000),
 tpm integer NOT NULL CHECK(tpm>0),
 initialized boolean NOT NULL DEFAULT false
);;
CREATE TABLE IF NOT EXISTS virtual_keys(
 digest char(64) PRIMARY KEY,
 tenant_id text NOT NULL REFERENCES tenants(id),
 enabled boolean NOT NULL DEFAULT true
);;
CREATE TABLE IF NOT EXISTS ledger(
 request_id uuid PRIMARY KEY, tenant_id text NOT NULL REFERENCES tenants(id),
 cache_tier text NOT NULL, provider text NOT NULL, fallback boolean NOT NULL,
 tokens_in bigint NOT NULL, tokens_out bigint NOT NULL,
 cost_nano bigint NOT NULL, saved_nano bigint NOT NULL, estimated boolean NOT NULL,
 status integer NOT NULL, ttft_ms double precision NOT NULL,
 latency_ms double precision NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);;
CREATE INDEX IF NOT EXISTS ledger_by_tenant ON ledger(tenant_id,created_at);;
CREATE OR REPLACE FUNCTION immutable_ledger() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'ledger is append-only'; END
$$;;
DO $$ BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname='no_ledger_changes' AND tgrelid='ledger'::regclass) THEN
 CREATE TRIGGER no_ledger_changes BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger
 FOR EACH STATEMENT EXECUTE FUNCTION immutable_ledger();
 END IF;
END $$;;
