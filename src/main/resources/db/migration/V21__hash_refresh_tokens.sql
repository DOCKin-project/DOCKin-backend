-- 리프레시 토큰은 SHA-256(hex)만 둔다 (#229). 있던 원문을 같은 식으로 바꿔 다시 로그인하지 않게 한다.
-- 되돌릴 수 없다. 앱을 이전 버전으로 내리면 갱신이 모두 실패한다(다시 로그인하면 된다).
UPDATE refresh_token SET token = encode(sha256(convert_to(token, 'UTF8')), 'hex');
