-- 유저×캠페인×일 노출 횟수를 하나 올린다. 상한을 넘으면 올리지 않는다.
-- 확인과 증가가 한 번에 일어나므로 동시 요청에서도 상한을 넘지 않는다.
-- KEYS[1] 노출 카운터
-- ARGV[1] 상한  ARGV[2] TTL(초)
-- 반환: 1 노출 가능, 0 상한 도달
local count = redis.call('INCR', KEYS[1])
if count == 1 then
    redis.call('EXPIRE', KEYS[1], ARGV[2])
end
if count > tonumber(ARGV[1]) then
    redis.call('DECR', KEYS[1])
    return 0
end
return 1
