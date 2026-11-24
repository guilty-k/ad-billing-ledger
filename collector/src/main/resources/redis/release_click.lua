-- 발행에 실패한 클릭의 예약을 되돌린다. 표식이 있을 때만 카운터를 줄인다(두 번 되돌리지 않는다).
-- KEYS[1] 소진 카운터  KEYS[2] 클릭 표식
-- ARGV[1] 금액
-- 반환: 줄인 뒤의 소진액, 되돌릴 예약이 없으면 -1
if redis.call('DEL', KEYS[2]) == 1 then
    return redis.call('DECRBY', KEYS[1], ARGV[1])
end
return -1
