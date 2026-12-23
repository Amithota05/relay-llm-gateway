-- Only release an outstanding reservation once, after the ledger commit.
local hold = redis.call('HGET',KEYS[5],ARGV[1])
if not hold then return 0 end
if not redis.call('GET',KEYS[1]) then return redis.error_reply('missing budget') end
local tokens = redis.call('HGET',KEYS[3],ARGV[1])
if tokens then
 redis.call('INCRBY',KEYS[4],tonumber(ARGV[3])-tonumber(tokens))
 redis.call('HSET',KEYS[3],ARGV[1],ARGV[3])
end
redis.call('INCRBY',KEYS[1],tonumber(ARGV[2])-tonumber(hold))
redis.call('HDEL',KEYS[5],ARGV[1])
return 1
