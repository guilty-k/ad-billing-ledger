-- 클릭 1건의 금액을 캠페인 소진 카운터에 더한다. 같은 클릭은 한 번만 더한다.
-- KEYS[1] 소진 카운터  KEYS[2] 클릭 표식
-- ARGV[1] 금액  ARGV[2] 표식 TTL(초)  ARGV[3] 카운터 TTL(초)
-- 반환: 더한 뒤의 소진액, 이미 센 클릭이면 -1
if redis.call('SET', KEYS[2], '1', 'NX', 'EX', ARGV[2]) then
    local spent = redis.call('INCRBY', KEYS[1], ARGV[1])
    redis.call('EXPIRE', KEYS[1], ARGV[3])
    return spent
end
return -1
