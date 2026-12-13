/*
 * 내부 API의 서비스 토큰 확인 필터(설계 2026-12-14 §7).
 * Authorization: Bearer <SPRING_SERVICE_TOKEN> 이 아니면 컨트롤러에 가기 전에 401로 끝낸다.
 *
 * 누가 부르나: 서블릿 컨테이너. InternalSecurityConfig가 /internal/v1/* 에만 등록하므로 외부 API에는 적용되지 않는다.
 *              (@Component를 붙이면 모든 주소에 적용되므로 붙이지 않는다.)
 * 무엇을 부르나: 통과하면 다음 필터와 컨트롤러. 거절하면 공통 오류 본문(ErrorResponse)을 직접 쓴다.
 *              필터는 컨트롤러 밖이라 BApiExceptionHandler가 처리해 주지 않는다.
 *
 * 토큰 값은 로그, 예외 메시지, 응답 어디에도 남기지 않는다.
 * 실행별 권한(run capability)은 도구 호출마다 agentrun의 ToolCallAspect가 확인한다.
 */
package com.teamplemate.shared.security;

import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.error.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

// OncePerRequestFilter: 한 요청에 한 번만 실행되게 해 주는 Spring의 필터 기반 클래스
public class InternalServiceTokenFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    // 설정이 없으면 빈 배열이고, 이때는 어떤 요청도 통과하지 못한다
    private final byte[] expected;
    private final JsonMapper json;

    /**
     * @param serviceToken 설정한 서비스 토큰. null이나 공백이면 모두 거절한다
     * @param json         오류 본문을 쓸 JSON 변환기
     */
    public InternalServiceTokenFilter(String serviceToken, JsonMapper json) {
        this.expected = serviceToken == null || serviceToken.isBlank()
                ? new byte[0]
                : serviceToken.getBytes(StandardCharsets.UTF_8);
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (authorized(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            chain.doFilter(request, response);
            return;
        }
        reject(response);
    }

    private boolean authorized(String header) {
        // 설정이 비었을 때 빈 토큰끼리 같다고 판단하지 않도록 먼저 거절한다
        if (expected.length == 0 || header == null || !header.startsWith(BEARER)) {
            return false;
        }
        byte[] given = header.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8);
        // 상수 시간 비교: 앞에서부터 몇 글자가 맞았는지가 응답 시간으로 드러나지 않는다.
        // 비교 시간은 첫 번째 인자(보낸 값)의 길이에만 달려 있어 진짜 토큰의 길이도 드러나지 않는다
        return MessageDigest.isEqual(given, expected);
    }

    // BApiExceptionHandler와 같은 형식(code, message, requestId, fieldErrors)으로 응답한다
    private void reject(HttpServletResponse response) throws IOException {
        ErrorCode code = ErrorCode.UNAUTHENTICATED;
        String requestId = "req_" + UUID.randomUUID();
        response.setStatus(code.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("X-Request-Id", requestId);
        response.getWriter().write(json.writeValueAsString(
                new ErrorResponse(code.name(), code.defaultMessage(), requestId, List.of())));
    }
}
