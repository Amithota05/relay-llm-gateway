-- Smoke test for a migrated demo database. All changes are rolled back.
BEGIN;
SET LOCAL lock_timeout='2s';
SET LOCAL statement_timeout='5s';
DO $test$
DECLARE
 current_hash text;
 candidate text := encode(sha256(convert_to(gen_random_uuid()::text,'UTF8')),'hex');
BEGIN
 SELECT digest INTO STRICT current_hash FROM virtual_keys
 WHERE tenant_id='demo' AND is_bootstrap AND enabled AND revoked_at IS NULL;
 IF NOT relay_bootstrap(current_hash) THEN RAISE EXCEPTION 'Startup failed'; END IF;
 IF NOT relay_bootstrap(candidate,current_hash) THEN RAISE EXCEPTION 'Rotation failed'; END IF;
 IF relay_bootstrap(current_hash) OR NOT relay_bootstrap(candidate) THEN
   RAISE EXCEPTION 'Unexpected restart behavior';
 END IF;
 IF NOT EXISTS (SELECT FROM virtual_keys WHERE digest=current_hash AND NOT enabled AND revoked_at IS NOT NULL) THEN
   RAISE EXCEPTION 'Revocation failed';
 END IF;
 UPDATE virtual_keys SET expires_at=now() WHERE digest=candidate;
 IF relay_bootstrap(candidate) THEN RAISE EXCEPTION 'Expiry failed'; END IF;
END
$test$;
ROLLBACK;
SELECT count(*) AS active_bootstrap_keys FROM virtual_keys
 WHERE tenant_id='demo' AND is_bootstrap AND enabled AND revoked_at IS NULL
 AND (expires_at IS NULL OR expires_at>now());
