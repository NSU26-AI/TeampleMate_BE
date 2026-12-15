package com.teamplemate.job.service;

import com.teamplemate.job.dto.JobResponse;
import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JobQueryService {
    private static final Set<String> PUBLIC_STAGES = Set.of("CONVERT", "STT", "EXTRACT", "ASSIGN");
    private static final Set<String> PUBLIC_ERRORS = Set.of("EXTRACTION_FAILED", "NO_VALID_CONTENT",
            "DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR");
    private final JobRepository jobs;
    private final UserService users;
    // 팀 회의 정리 작업은 방 멤버가 볼 수 있어서(A010) 그 방의 활성 멤버인지 확인한다(이슈 #109)
    private final RoomLookupService rooms;

    public JobQueryService(JobRepository jobs, UserService users, RoomLookupService rooms) {
        this.jobs = jobs;
        this.users = users;
        this.rooms = rooms;
    }

    /**
     * 작업 상태를 조회한다(A010).
     *
     * 순서가 중요하다. 소현이 만든 개인 시간표 경로(요청자 본인 작업만 조회)를 원래 코드 그대로
     * 먼저 타서, 기존 테스트(저장소 예외 주입 등)와 계약을 깨지 않는다. 그 경로에서 처리되지 않을 때만
     * 이번 이슈(#109)에서 추가한 팀 회의 작업 경로를 본다.
     *
     * @param userId 요청자 ID
     * @param rawId  문자열로 직렬화된 작업 ID
     * @throws ApiException VALIDATION_ERROR(ID 형식 오류), RESOURCE_NOT_FOUND(없거나 볼 수 없음, 존재 여부를 숨긴다)
     */
    @Transactional(readOnly = true)
    public JobResponse get(long userId, String rawId) {
        long jobId = id(rawId);
        users.requireActive(userId);

        // 1) 기존 개인 시간표 경로: 요청자 소유 작업만 먼저 찾는다(원본과 동일한 저장소 호출)
        var own = jobs.findByIdAndOwnerUserId(jobId, userId);
        if (own.isPresent()) {
            var job = own.get();
            if (job.kind() == AsyncJob.Kind.TIMETABLE_PARSE && job.roomId() == null) {
                return toResponse(job, "TIMETABLE");
            }
        }

        // 2) 방 단위 작업: 소유자가 아니어도 그 방의 활성 멤버면 볼 수 있다
        var job = jobs.findById(jobId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if ((job.kind() == AsyncJob.Kind.MEETING_PROCESS || job.kind() == AsyncJob.Kind.ASSIGNMENT_PARSE)
                && job.roomId() != null) {
            boolean member = rooms.activeMemberUsers(job.roomId()).stream().anyMatch(m -> m.userId() == userId);
            if (member) {
                return toResponse(job, job.kind() == AsyncJob.Kind.MEETING_PROCESS ? "MEETING" : "ASSIGNMENT");
            }
        }

        // 3) 그 밖의 모든 경우는 존재 여부까지 숨겨 404로 답한다(CLAUDE.md 6절)
        throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
    }

    /**
     * 두 경로가 공유하는 응답 변환. stage는 공개 목록에 있고 QUEUED가 아닐 때만, 오류 코드는 실패일 때
     * 공개 목록 안의 값만 내보낸다. 직접 입력(manualEntry)은 시간표 작업이 실패했고 결과 자원이 있을 때만 true다.
     */
    private static JobResponse toResponse(AsyncJob job, String resourceType) {
        boolean failed = job.status() == AsyncJob.Status.FAILED;
        String error = failed ? publicError(job.errorCode()) : null;
        String stage = job.status() != AsyncJob.Status.QUEUED && job.stage() != null
                && PUBLIC_STAGES.contains(job.stage()) ? job.stage() : null;
        String resourceId = job.resourceId() == null ? null : job.resourceId().toString();
        boolean manualEntry = failed && resourceId != null
                && (job.kind() == AsyncJob.Kind.TIMETABLE_PARSE || job.kind() == AsyncJob.Kind.ASSIGNMENT_PARSE);
        return new JobResponse(job.getId().toString(), job.kind().name(), job.status().name(), stage,
                resourceId == null ? null : resourceType, resourceId, error, manualEntry);
    }

    private static String publicError(String code) {
        return code != null && PUBLIC_ERRORS.contains(code) ? code : "INTERNAL_ERROR";
    }

    private static long id(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }
}
