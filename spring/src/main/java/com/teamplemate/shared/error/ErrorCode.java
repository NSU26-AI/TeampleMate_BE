/*
 * 방·B 도메인과 멱등 기반이 쓰는 공통 오류 코드표.
 * 서비스가 ApiException에 담아 던지면 각 컨트롤러의 처리기가 이 표의 HTTP 상태와 메시지로 응답한다.
 * 기준: API 명세 1절 "공통 오류". 코드 이름은 프런트가 분기에 쓰므로 바꾸지 않는다.
 * 인증 전용 코드는 AuthException으로 분리한다.
 */
package com.teamplemate.shared.error;

import org.springframework.http.HttpStatus;

public enum ErrorCode {

    // 400: 요청 자체를 고쳐야 한다
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
    INVALID_FIELD_COMBINATION(HttpStatus.BAD_REQUEST, "함께 쓸 수 없는 항목이 있습니다."),

    // 401: 요청자가 누구인지 확인하지 못했다
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),

    // 403: 권한이 없다
    FORBIDDEN(HttpStatus.FORBIDDEN, "이 작업을 할 권한이 없습니다."),
    INVALID_RUN_CAPABILITY(HttpStatus.FORBIDDEN, "에이전트 실행 권한이 올바르지 않습니다."),

    // 404: 없거나, 타인의 PRIVATE 자원이라 존재를 숨긴다(CLAUDE.md 6절)
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 정보를 찾을 수 없습니다."),
    TIMETABLE_NOT_FOUND(HttpStatus.NOT_FOUND, "확정된 시간표가 없습니다."),
    INVITE_EXPIRED(HttpStatus.GONE, "만료되거나 폐기된 초대입니다."),

    // 409: 지금 자원의 상태와 맞지 않는다
    VERSION_CONFLICT(HttpStatus.CONFLICT, "다른 곳에서 먼저 변경했습니다. 새로 불러온 뒤 다시 시도해 주세요."),
    INVALID_STATE(HttpStatus.CONFLICT, "지금 상태에서는 할 수 없는 작업입니다."),
    NICKNAME_TAKEN(HttpStatus.CONFLICT, "이미 사용 중인 방 닉네임입니다."),
    TIMETABLE_REQUIRED(HttpStatus.CONFLICT, "확정 시간표를 먼저 등록해 주세요."),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "같은 멱등 키를 다른 요청에 사용할 수 없습니다."),
    REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "같은 요청을 처리 중입니다. 잠시 후 다시 시도해 주세요."),
    APPROVAL_VERSION_MISMATCH(HttpStatus.CONFLICT, "승인하려는 초안이 최신 버전이 아닙니다."),
    APPROVAL_EXPIRED(HttpStatus.CONFLICT, "승인 가능한 시간이 지났습니다."),
    REPORT_NOT_CONFIRMED(HttpStatus.CONFLICT, "아직 모든 팀원이 리포트를 확인하지 않았습니다."),
    RUBRIC_REQUIRED(HttpStatus.CONFLICT, "평가 항목을 먼저 확정해 주세요."),

    // 429: 코드가 정한 횟수 제한(PRD "코드가 지키는 규칙")
    FOLLOWUP_LIMIT(HttpStatus.TOO_MANY_REQUESTS, "같은 사람에게는 하루에 한 번만 질문할 수 있습니다."),
    TOOL_BUDGET_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "한 번의 실행에서 쓸 수 있는 도구 호출 횟수를 넘었습니다."),

    FILE_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "파일 크기 제한을 초과했습니다."),
    UNSUPPORTED_FILE_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 파일 형식입니다."),

    // 422: 요청은 올바르지만 내용을 처리할 수 없다(명세 1절: 확인·직접 입력으로 안내). 회의 녹음 정리가 쓴다
    NO_VALID_CONTENT(HttpStatus.UNPROCESSABLE_CONTENT, "처리할 수 있는 내용이 없습니다. 내용을 직접 입력해 주세요."),
    EXTRACTION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "내용을 정리하지 못했습니다. 확인 후 직접 입력해 주세요."),

    // 5xx: 서버나 외부 의존성의 문제
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버에서 오류가 발생했습니다."),
    DEPENDENCY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "외부 서비스에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.");

    private final HttpStatus status;
    private final String defaultMessage;

    ErrorCode(HttpStatus status, String defaultMessage) {
        this.status = status;
        this.defaultMessage = defaultMessage;
    }

    /** 이 오류의 HTTP 상태. */
    public HttpStatus status() {
        return status;
    }

    /** 따로 메시지를 지정하지 않았을 때 사용자에게 보여 줄 문장. */
    public String defaultMessage() {
        return defaultMessage;
    }
}
