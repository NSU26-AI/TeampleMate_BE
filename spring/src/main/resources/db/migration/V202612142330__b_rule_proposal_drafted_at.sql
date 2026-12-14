-- 지금 버전의 초안을 쓴 방 시각(이슈 #30). ERD에 없는 컬럼이다.
-- 게시되지 못하고 멈춘 데이터 패턴 초안을 시간이 지나면 무시하려면 필요하다.
-- created_at은 서버 시계라 데모 시간 이동(F-17)을 따르지 않는다.
-- NULL이면 created_at으로 본다(이 컬럼 전에 저장한 행).
alter table rule_proposals add column drafted_at timestamptz;
