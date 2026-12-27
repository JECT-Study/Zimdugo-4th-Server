-- KEYS[1] 세션 키: 현재 refresh token의 해시 문자열 (이전 배포와 같은 형식)
-- KEYS[2] 유예 키: 마지막 교체 기록 (previous, current: 해시 / jti, issuedAt: current를 다시 서명할 값)
-- ARGV: 요청 토큰 해시, 새 토큰 해시, 새 토큰 jti, 새 토큰 발급 시각(초), 세션 TTL(초), 유예(초)
local current = redis.call('GET', KEYS[1])
if not current then
  return {'NOT_FOUND'}
end

-- 유예 안에서는 직전 토큰과 현재 토큰 모두 같은 현재 토큰을 돌려받는다.
-- 유예 기록이 세션 키와 다르면(롤백된 이전 배포가 교체한 경우) 쓰지 않는다.
local last = redis.call('HMGET', KEYS[2], 'previous', 'current', 'jti', 'issuedAt')
if last[2] == current and (ARGV[1] == current or ARGV[1] == last[1]) then
  return {'WITHIN_GRACE', last[3], last[4]}
end

if ARGV[1] ~= current then
  redis.call('DEL', KEYS[1], KEYS[2])
  return {'REUSED'}
end

redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[5])
redis.call('HSET', KEYS[2], 'previous', ARGV[1], 'current', ARGV[2], 'jti', ARGV[3], 'issuedAt', ARGV[4])
redis.call('EXPIRE', KEYS[2], ARGV[6])
return {'ROTATED', ARGV[3], ARGV[4]}
