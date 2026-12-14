/*
 * 담당 후보의 정보(스킬, 가용 시간, 시험 주간)를 묻는 포트. 사용자, 방, 시간표는 A 도메인 소유다.
 *
 * 누가 부르나: task 도메인의 배분 유스케이스(담당 제안, 재배분). 여기에 현재 업무량을 합쳐
 *              AssignmentScorePolicy 에 넘긴다(분담안 2절 "시간표→담당 제안").
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 서비스가 완성되면 연결한다.
 */
package com.teamplemate.task.port;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 담당 후보 조회. */
public interface AssigneeCandidatePort {

    /**
     * @param roomId 방 ID
     * @param until  가용 시간을 셀 마지막 시각. A094(rank_assignees) 요청에는 taskId 가 있어 그 할 일의 마감(이미 지났으면 지금부터 7일)을 넘긴다.
     *               A093(get_member_workload)은 업무량을 세는 기간의 끝(MemberWorkloadService가 정한다)을 넘긴다
     * @return ACTIVE 멤버의 프로필만. 나간 멤버는 담당 후보가 아니다
     */
    List<AssigneeProfile> findActiveProfiles(long roomId, Instant until);

    /**
     * 후보 한 명의 정보.
     *
     * @param memberId         팀원 ID
     * @param skills           할 줄 아는 스킬. 없으면 빈 Set
     * @param availableMinutes until 까지의 가용 시간(분). 시험 주간의 절반 처리를 하기 전 값이다
     *                         (절반 처리는 B의 점수 정책이 한 번만 한다)
     * @param examWeek         시험 주간 여부
     * @throws IllegalArgumentException skills 가 null 이거나 availableMinutes 가 음수일 때
     */
    record AssigneeProfile(long memberId, Set<String> skills, int availableMinutes, boolean examWeek) {

        // compact constructor: 필드가 채워지기 직전에 실행되는 검증 자리다.
        public AssigneeProfile {
            if (skills == null) {
                throw new IllegalArgumentException("skills 는 null 일 수 없습니다. 스킬이 없으면 빈 Set 을 넘깁니다.");
            }
            // Set.copyOf 는 null 원소에 NPE 를 던지므로 먼저 확인한다(Set.of 의 contains(null)은 NPE 라 stream 으로 본다).
            if (skills.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("skills 에는 null 을 담을 수 없습니다.");
            }
            if (availableMinutes < 0) {
                throw new IllegalArgumentException("가용 분은 음수일 수 없습니다.");
            }
            // 호출자가 원본 Set 을 나중에 바꿔도 영향이 없도록 읽기 전용 복사본을 보관한다.
            skills = Set.copyOf(skills);
        }
    }
}
