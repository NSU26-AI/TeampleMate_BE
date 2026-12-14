-- 규칙 제안이 끝난(PUBLISHED, HELD) 방 시각. ERD에 없는 컬럼이다(이슈 #30).
-- 데이터 패턴 제안을 끝난 지 14일 안에 다시 올리지 않으려면 그 시각이 필요하다.
-- updated_at은 서버 시계라 데모 시간 이동(F-17)을 따르지 않아 따로 둔다.
alter table rule_proposals add column closed_at timestamptz;
