-- Keys: budget, time index, token counts, running token sum, outstanding holds.
-- Args: id, upper cost, cap, upper tokens, RPM, TPM. All amounts are integer nano-USD.
local now = redis.call('TIME')
local ms = now[1]*1000 + math.floor(now[2]/1000)
local total = tonumber(redis.call('GET', KEYS[1]))
if not total then return 'state_missing' end
local expired = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ms-60000)
local used = tonumber(redis.call('GET',KEYS[4]) or '0')
for _,id in ipairs(expired) do
  used = used - tonumber(redis.call('HGET',KEYS[3],id))
  redis.call('HDEL',KEYS[3],id)
end
if #expired > 0 then
  redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',ms-60000)
  redis.call('SET',KEYS[4],used)
end
if total + tonumber(ARGV[2]) > tonumber(ARGV[3]) then return 'budget_exceeded' end
if redis.call('ZCARD',KEYS[2]) >= tonumber(ARGV[5]) then return 'rpm_exceeded' end
if used + tonumber(ARGV[4]) > tonumber(ARGV[6]) then return 'tpm_exceeded' end
redis.call('INCRBY',KEYS[1],ARGV[2])
redis.call('HSET',KEYS[5],ARGV[1],ARGV[2])
redis.call('ZADD',KEYS[2],ms,ARGV[1])
redis.call('HSET',KEYS[3],ARGV[1],ARGV[4])
redis.call('SET',KEYS[4],used+tonumber(ARGV[4]))
return 'ok'
