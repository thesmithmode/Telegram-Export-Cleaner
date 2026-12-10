local background = ARGV[1] == 'background'
local chat_key = #KEYS == (background and 3 or 2) and KEYS[2]
local background_key = background and KEYS[#KEYS]
local delay = redis.call('PTTL', KEYS[1])
if chat_key then delay = math.max(delay, redis.call('PTTL', chat_key)) end
if background_key then delay = math.max(delay, redis.call('PTTL', background_key)) end
if delay > 0 then return delay end
redis.call('PSETEX', KEYS[1], 40, '1')
if chat_key then redis.call('PSETEX', chat_key, 1000, '1') end
if background_key then redis.call('PSETEX', background_key, 200, '1') end
return 0
