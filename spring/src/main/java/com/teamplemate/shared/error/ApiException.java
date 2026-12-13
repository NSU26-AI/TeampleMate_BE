/*
 * B 서비스가 규칙 위반이나 실패를 알릴 때 던지는 예외.
 * 컨트롤러까지 올라가면 BApiExceptionHandler가 ErrorResponse로 바꿔 응답한다.
 * RuntimeException이므로 @Transactional service에서 던지면 트랜잭션이 롤백된다.
 */
package com.teamplemate.shared.error;

public class ApiException extends RuntimeException {

    private final ErrorCode code;

    /** 코드표의 기본 메시지로 응답한다. */
    public ApiException(ErrorCode code) {
        this(code, code.defaultMessage());
    }

    /**
     * 상황에 맞는 메시지를 지정한다.
     * 이 메시지는 응답에 그대로 나가므로 고충 원문, 저장 경로, 토큰 같은 값을 넣지 않는다.
     */
    public ApiException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * 원인 예외를 담는다. 응답은 코드표의 기본 메시지이고, 원인은 5xx일 때 로그에 타입과 발생 위치만 남는다.
     * 원인의 메시지는 응답에도 로그에도 쓰지 않는다.
     */
    public ApiException(ErrorCode code, Throwable cause) {
        super(code.defaultMessage(), cause);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
