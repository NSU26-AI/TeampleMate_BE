-- 검토를 통과한 방 시각. 데이터 패턴 제안은 동의할 제보자가 없어 이 시각이 게시 배치의 기준이다(A104).
-- proposal_reviews.created_at은 서버 시계라 데모 시간 이동(F-17)이 반영되지 않아 따로 둔다.
alter table rule_proposals add column passed_at timestamptz;
