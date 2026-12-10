local delay = redis.call('PTTL', KEYS[1])
if #KEYS == 2 then delay = math.max(delay, redis.call('PTTL', KEYS[2])) end
if delay > 0 then return delay end
redis.call('PSETEX', KEYS[1], 40, '1')
if #KEYS == 2 then redis.call('PSETEX', KEYS[2], 1000, '1') end
return 0
