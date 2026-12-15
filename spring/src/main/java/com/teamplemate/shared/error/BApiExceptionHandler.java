/*
 * B 컨트롤러의 예외를 공통 오류 응답(ErrorResponse)으로 바꾸는 처리기.
 *
 * 대상은 B가 담당하는 다섯 패키지의 컨트롤러뿐이다(basePackages).
 * A 컨트롤러의 동작을 바꾸지 않으려고 전역 필터, 로그 레벨, Jackson 설정은 두지 않는다.
 * 주소를 못 찾거나 메서드가 틀린 경우처럼 컨트롤러가 정해지기 전의 오류에는 적용되지 않는다.
 *
 * 로그 규칙: 예외 메시지에는 고충 원문 같은 민감한 글이 섞일 수 있으므로(API 명세 1절)
 * 원인 예외를 포함해 어떤 메시지도 남기지 않는다. 예외 타입, 발생 위치, requestId만 남긴다.
 */
package com.teamplemate.shared.error;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.annotation.Annotation;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.annotation.Order;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.HttpMediaTypeException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

// @RestControllerAdvice: 대상 컨트롤러에서 난 예외를 여기서 받아 응답으로 바꾼다
@RestControllerAdvice(basePackages = {
        "com.teamplemate.task",
        "com.teamplemate.conversation",
        "com.teamplemate.complaint",
        "com.teamplemate.vote",
        "com.teamplemate.report",
        "com.teamplemate.agentrun",
        "com.teamplemate.meeting"
}, assignableTypes = com.teamplemate.room.controller.RoomStatusToolController.class)
// assignableTypes: A090 get_room_status는 room 패키지에 있지만 B 도구 API라 이 처리기를 쓴다.
// room 패키지 전체를 넣으면 A 컨트롤러 동작이 바뀌고, A의 RoomExceptionHandler는 헤더·본문 검증 실패
// (HandlerMethodValidationException)를 몰라 500으로 답하기 때문이다.
// 나중에 전역 처리기가 생겨도 B 컨트롤러에는 이 처리기가 먼저 적용되게 한다
@Order(Ordered.HIGHEST_PRECEDENCE)
public class BApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(BApiExceptionHandler.class);

    private static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final String REQUEST_ID_ATTRIBUTE = BApiExceptionHandler.class.getName() + ".requestId";

    // advice의 @ModelAttribute 메서드는 대상 컨트롤러의 메서드가 실행되기 전에 호출된다.
    // 성공 응답에도 X-Request-Id가 붙어야 하므로 여기서 먼저 만든다
    @ModelAttribute
    void assignRequestId(HttpServletRequest request, HttpServletResponse response) {
        requestId(request, response);
    }

    // B 서비스가 알린 규칙 위반과 실패
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorResponse> handleApiException(ApiException e, HttpServletRequest request,
                                                     HttpServletResponse response) {
        // 500/503은 requestId로 원인을 찾아야 하므로(API 명세 1절) 로그를 남긴다. 4xx는 정상적인 거절이라 남기지 않는다
        if (e.code().status().is5xxServerError()) {
            logFailure(e, request, response);
        }
        return respond(e.code(), e.getMessage(), List.of(), request, response);
    }

    // @Valid 본문 검증 실패
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorResponse> handleInvalidBody(MethodArgumentNotValidException e, HttpServletRequest request,
                                                    HttpServletResponse response) {
        List<ErrorResponse.FieldViolation> violations = e.getBindingResult().getFieldErrors().stream()
                .map(BApiExceptionHandler::violation)
                .toList();
        return invalid(violations, request, response);
    }

    // 컨트롤러 메서드의 파라미터에 직접 붙인 제약(@Max 등) 위반.
    // 이런 제약이 있는 메서드에서는 @Valid 본문의 오류도 MethodArgumentNotValidException 대신 여기로 온다
    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ErrorResponse> handleInvalidParameter(HandlerMethodValidationException e,
                                                         HttpServletRequest request, HttpServletResponse response) {
        // 반환값이 제약을 어긴 것은 요청이 아니라 서버의 잘못이다
        if (e.isForReturnValue()) {
            return handleUnexpected(e, request, response);
        }
        List<ErrorResponse.FieldViolation> violations = e.getParameterValidationResults().stream()
                .flatMap(result -> violations(result).stream())
                .toList();
        return invalid(violations, request, response);
    }

    // 필수 쿼리 파라미터, 헤더, 쿠키, 파일 파트 누락
    @ExceptionHandler({MissingRequestValueException.class, MissingServletRequestPartException.class})
    ResponseEntity<ErrorResponse> handleMissingValue(HttpServletRequest request, HttpServletResponse response) {
        return invalid(List.of(), request, response);
    }

    // MissingPathVariableException은 위 MissingRequestValueException의 하위 타입이지만,
    // 주소와 @PathVariable 선언이 어긋난 서버 코드의 실수라서 따로 받아 500으로 응답한다
    @ExceptionHandler(MissingPathVariableException.class)
    ResponseEntity<ErrorResponse> handleMissingPathVariable(MissingPathVariableException e,
                                                            HttpServletRequest request,
                                                            HttpServletResponse response) {
        return handleUnexpected(e, request, response);
    }

    // 깨진 JSON, 경로 변수나 파라미터의 타입 불일치.
    // 예외 메시지에는 보낸 원문이 들어 있으므로 응답에도 로그에도 쓰지 않는다
    @ExceptionHandler({HttpMessageNotReadableException.class, TypeMismatchException.class})
    ResponseEntity<ErrorResponse> handleUnreadable(HttpServletRequest request, HttpServletResponse response) {
        return invalid(List.of(), request, response);
    }

    // 지원하지 않는 Content-Type(415)과 만들 수 없는 Accept(406). HttpMediaTypeException은 둘의 상위 타입이다.
    // API 명세의 415 코드는 파일 업로드용이고 JSON 요청용 코드는 없어 400 VALIDATION_ERROR로 답한다
    @ExceptionHandler(HttpMediaTypeException.class)
    ResponseEntity<ErrorResponse> handleMediaType(HttpServletRequest request, HttpServletResponse response) {
        return invalid(List.of(), request, response);
    }

    // @Version 낙관적 잠금 실패. JPA의 ObjectOptimisticLockingFailureException도 이 타입의 하위다
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ErrorResponse> handleConflict(HttpServletRequest request, HttpServletResponse response) {
        return respond(ErrorCode.VERSION_CONFLICT, request, response);
    }

    // 위에서 잡지 않은 모든 예외
    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> handleUnexpected(Exception e, HttpServletRequest request,
                                                   HttpServletResponse response) {
        logFailure(e, request, response);
        return respond(ErrorCode.INTERNAL_ERROR, request, response);
    }

    // 파라미터 하나의 검증 결과를 응답 항목으로 바꾼다
    private static List<ErrorResponse.FieldViolation> violations(ParameterValidationResult result) {
        // ParameterErrors: 파라미터가 객체(@Valid 본문 등)라서 객체 안의 필드별로 오류가 있는 경우
        if (result instanceof ParameterErrors errors) {
            return errors.getFieldErrors().stream()
                    .map(BApiExceptionHandler::violation)
                    .toList();
        }
        String name = requestName(result.getMethodParameter());
        return result.getResolvableErrors().stream()
                .map(error -> new ErrorResponse.FieldViolation(name, error.getDefaultMessage()))
                .toList();
    }

    private static ErrorResponse.FieldViolation violation(FieldError error) {
        // 형 변환 실패(isBindingFailure)의 기본 메시지에는 보낸 값과 자바 타입 이름이 들어 있어 내보내지 않는다
        String reason = error.isBindingFailure() ? "형식이 올바르지 않습니다." : error.getDefaultMessage();
        return new ErrorResponse.FieldViolation(error.getField(), reason);
    }

    // 클라이언트가 보낸 이름을 찾는다. 예: @RequestParam("pageSize") int size -> "pageSize"
    private static String requestName(MethodParameter parameter) {
        for (Annotation annotation : parameter.getParameterAnnotations()) {
            if (annotation instanceof RequestParam || annotation instanceof RequestHeader
                    || annotation instanceof PathVariable || annotation instanceof CookieValue) {
                // getAnnotationAttributes는 value와 name 별칭을 맞춰 주므로 name만 보면 된다
                String name = (String) AnnotationUtils.getAnnotationAttributes(annotation).get("name");
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        // 이름을 따로 지정하지 않으면 자바 변수 이름이 곧 요청 이름이다(Spring Boot가 -parameters로 컴파일한다)
        return parameter.getParameterName();
    }

    private ResponseEntity<ErrorResponse> invalid(List<ErrorResponse.FieldViolation> violations,
                                                  HttpServletRequest request, HttpServletResponse response) {
        return respond(ErrorCode.VALIDATION_ERROR, ErrorCode.VALIDATION_ERROR.defaultMessage(), violations,
                request, response);
    }

    private ResponseEntity<ErrorResponse> respond(ErrorCode code, HttpServletRequest request,
                                                  HttpServletResponse response) {
        return respond(code, code.defaultMessage(), List.of(), request, response);
    }

    private ResponseEntity<ErrorResponse> respond(ErrorCode code, String message,
                                                  List<ErrorResponse.FieldViolation> violations,
                                                  HttpServletRequest request, HttpServletResponse response) {
        // Content-Type을 고정한다. 클라이언트의 Accept가 JSON이 아닌 주소(PDF 등)에서도 오류 본문을 쓸 수 있다
        return ResponseEntity.status(code.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ErrorResponse(code.name(), message, requestId(request, response), violations));
    }

    /**
     * 이 요청의 ID를 돌려준다. 아직 없으면 만들어 요청 속성과 응답 헤더에 넣는다.
     * 컨트롤러 메서드 전에(인터셉터 등) 예외가 나면 assignRequestId가 실행되지 않으므로 여기서도 만든다.
     * 클라이언트가 보낸 X-Request-Id는 로그를 섞을 수 있어 쓰지 않는다.
     */
    private String requestId(HttpServletRequest request, HttpServletResponse response) {
        String requestId = (String) request.getAttribute(REQUEST_ID_ATTRIBUTE);
        if (requestId == null) {
            requestId = "req_" + UUID.randomUUID();
            request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
        }
        response.setHeader(REQUEST_ID_HEADER, requestId);
        return requestId;
    }

    // 로그 객체에 예외를 그대로 넘기면 메시지가 찍히므로, 타입과 스택 위치만 직접 문자열로 만든다
    private void logFailure(Exception e, HttpServletRequest request, HttpServletResponse response) {
        StringBuilder trace = new StringBuilder();
        // cause가 서로를 가리키는 경우에도 끝나도록 이미 본 예외를 기억한다
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = e; t != null && seen.add(t); t = t.getCause()) {
            trace.append(trace.isEmpty() ? "" : "\nCaused by: ").append(t.getClass().getName());
            for (StackTraceElement frame : t.getStackTrace()) {
                trace.append("\n\tat ").append(frame);
            }
        }
        log.error("처리 실패 requestId={}\n{}", requestId(request, response), trace);
    }
}
