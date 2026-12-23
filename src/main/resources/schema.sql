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
-- Existing keys have unknown creation dates. Only new rows get a timestamp.
ALTER TABLE virtual_keys
 ADD COLUMN IF NOT EXISTS created_at timestamptz,
 ADD COLUMN IF NOT EXISTS last_used_at timestamptz,
 ADD COLUMN IF NOT EXISTS expires_at timestamptz,
 ADD COLUMN IF NOT EXISTS revoked_at timestamptz,
 ADD COLUMN IF NOT EXISTS label text,
 ADD COLUMN IF NOT EXISTS is_bootstrap boolean NOT NULL DEFAULT false;;
ALTER TABLE virtual_keys ALTER COLUMN created_at SET DEFAULT now();;
CREATE UNIQUE INDEX IF NOT EXISTS one_enabled_bootstrap
 ON virtual_keys(tenant_id) WHERE is_bootstrap AND enabled;;
CREATE OR REPLACE FUNCTION relay_key_state() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.revoked_at IS NOT NULL THEN
   NEW.revoked_at := OLD.revoked_at;
   NEW.enabled := false;
 ELSIF OLD.enabled AND NOT NEW.enabled THEN
   NEW.revoked_at := clock_timestamp();
 ELSIF NEW.revoked_at IS NOT NULL THEN
   NEW.enabled := false;
 END IF;
 RETURN NEW;
END
$$;;
CREATE OR REPLACE TRIGGER relay_key_state_change
 BEFORE UPDATE OF enabled, revoked_at ON virtual_keys
 FOR EACH ROW EXECUTE FUNCTION relay_key_state();;

-- NULL previous digest means startup. A rotation requires the current digest.
CREATE OR REPLACE FUNCTION relay_bootstrap(next_hash text, previous_hash text DEFAULT NULL)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 IF next_hash IS NULL OR next_hash !~ '^[0-9a-f]{64}$' THEN
   RAISE EXCEPTION 'Invalid bootstrap digest';
 END IF;
 PERFORM 1 FROM tenants WHERE id='demo' FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'Missing bootstrap tenant'; END IF;
 IF previous_hash IS NOT NULL THEN
   IF previous_hash !~ '^[0-9a-f]{64}$'
      OR EXISTS (SELECT 1 FROM virtual_keys WHERE digest=next_hash) THEN
     RAISE EXCEPTION 'Rotation requires a fresh key';
   END IF;
   UPDATE virtual_keys SET enabled=false
    WHERE tenant_id='demo' AND is_bootstrap AND enabled AND digest=previous_hash;
   IF NOT FOUND THEN RAISE EXCEPTION 'Stale bootstrap rotation'; END IF;
 ELSIF EXISTS (SELECT 1 FROM virtual_keys WHERE tenant_id='demo') THEN
   IF EXISTS (SELECT 1 FROM virtual_keys WHERE tenant_id='demo' AND is_bootstrap) THEN
     RETURN EXISTS (SELECT 1 FROM virtual_keys WHERE tenant_id='demo'
       AND is_bootstrap AND enabled AND digest=next_hash AND revoked_at IS NULL
       AND (expires_at IS NULL OR expires_at>statement_timestamp()));
   END IF;
   -- Upgrade only the matching legacy key, never guess among other keys.
   UPDATE virtual_keys SET is_bootstrap=true, label=coalesce(label,'bootstrap')
    WHERE tenant_id='demo' AND digest=next_hash AND enabled AND revoked_at IS NULL
      AND (expires_at IS NULL OR expires_at>statement_timestamp());
   RETURN FOUND;
 END IF;
 INSERT INTO virtual_keys(digest,tenant_id,label,is_bootstrap)
 VALUES(next_hash,'demo','bootstrap',true) ON CONFLICT DO NOTHING;
 IF NOT FOUND THEN RAISE EXCEPTION 'Bootstrap registration conflict'; END IF;
 RETURN true;
END
$$;;
REVOKE EXECUTE ON FUNCTION relay_bootstrap(text,text) FROM PUBLIC;;
