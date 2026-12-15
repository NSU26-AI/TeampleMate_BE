/*
 * B 컨트롤러용 오류 응답(BApiExceptionHandler, ErrorCode, ApiException, ErrorResponse)의 테스트.
 * 기준: API 명세 1절 "공통 오류"와 openapi.json의 Error 스키마, CLAUDE.md 6절.
 *
 * DB와 애플리케이션 컨텍스트 없이 MockMvc standaloneSetup으로 컨트롤러와 오류 처리기만 조립한다.
 * B 컨트롤러는 com.teamplemate.task.BScopeTestController, B 밖의 컨트롤러는 아래 중첩 클래스다.
 */
package com.teamplemate.shared.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.jayway.jsonpath.JsonPath;
import com.teamplemate.task.BScopeTestController;
import jakarta.servlet.ServletException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

// OutputCaptureExtension: 테스트 중 콘솔에 찍힌 로그를 CapturedOutput으로 받아 검사할 수 있게 한다
@ExtendWith(OutputCaptureExtension.class)
class BApiExceptionHandlerTest {

    private MockMvc mockMvc;

    // 테스트가 바꾼 로그 레벨을 되돌리기 위해 보관한다
    private Level previousRootLevel;

    @BeforeEach
    void setUp() {
        // 로그 레벨을 운영 기본값(INFO)으로 고정한다. Spring 설정 없이 단독 실행하면 Logback 기본이 DEBUG라서,
        // Spring MVC 내부의 DEBUG 로그가 예외 메시지를 찍어 실행 순서에 따라 결과가 달라진다
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        previousRootLevel = root.getLevel();
        root.setLevel(Level.INFO);

        mockMvc = MockMvcBuilders.standaloneSetup(new BScopeTestController(), new OutsideBController())
                .setControllerAdvice(new BApiExceptionHandler())
                .build();
    }

    @AfterEach
    void restoreLogLevel() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(previousRootLevel);
    }

    // ------------------------------------------------------------------ 오류 코드표

    // 코드와 HTTP 상태가 명세의 표와 어긋나면 프런트의 분기 처리가 깨진다
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "VALIDATION_ERROR, 400",
            "INVALID_FIELD_COMBINATION, 400",
            "UNAUTHENTICATED, 401",
            "FORBIDDEN, 403",
            "INVALID_RUN_CAPABILITY, 403",
            "RESOURCE_NOT_FOUND, 404",
            "TIMETABLE_NOT_FOUND, 404",
            "INVITE_EXPIRED, 410",
            "FILE_TOO_LARGE, 413",
            "UNSUPPORTED_FILE_TYPE, 415",
            "NO_VALID_CONTENT, 422",
            "EXTRACTION_FAILED, 422",
            "VERSION_CONFLICT, 409",
            "INVALID_STATE, 409",
            "NICKNAME_TAKEN, 409",
            "TIMETABLE_REQUIRED, 409",
            "IDEMPOTENCY_KEY_REUSED, 409",
            "REQUEST_IN_PROGRESS, 409",
            "APPROVAL_VERSION_MISMATCH, 409",
            "APPROVAL_EXPIRED, 409",
            "REPORT_NOT_CONFIRMED, 409",
            "FOLLOWUP_LIMIT, 429",
            "TOOL_BUDGET_EXCEEDED, 429",
            "INTERNAL_ERROR, 500",
            "DEPENDENCY_UNAVAILABLE, 503"
    })
    @DisplayName("오류 코드는 API 명세의 HTTP 상태와 한국어 기본 메시지를 가진다")
    void errorCodeTable(String name, int expectedStatus) {
        ErrorCode code = ErrorCode.valueOf(name);

        assertThat(code.status().value()).isEqualTo(expectedStatus);
        // 기본 메시지는 사용자에게 보이므로 비어 있지 않은 한국어여야 한다
        assertThat(code.defaultMessage()).isNotBlank().containsPattern("[가-힣]");
    }

    @Test
    @DisplayName("등록된 공통 오류 코드 25개를 검증한다")
    void registeredErrorCodes() {
        // 위 표의 행 수와 같아야 한다. 코드를 추가하면 표에도 함께 넣게 만든다
        assertThat(Arrays.stream(ErrorCode.values()).map(Enum::name)).hasSize(25);
    }

    // ------------------------------------------------------------------ 오류 응답

    @Test
    @DisplayName("ApiException은 코드의 상태와 네 필드 오류 본문으로 응답한다(팔로업 한도 초과는 429)")
    void apiException() throws Exception {
        expectError(mockMvc.perform(get("/test/b/followup-limit")), 429, "FOLLOWUP_LIMIT")
                .andExpect(jsonPath("$.message").value(ErrorCode.FOLLOWUP_LIMIT.defaultMessage()))
                .andExpect(jsonPath("$.fieldErrors").value(empty()));
    }

    @Test
    @DisplayName("ApiException에 메시지를 지정하면 그 메시지로 응답한다")
    void apiExceptionWithMessage() throws Exception {
        expectError(mockMvc.perform(get("/test/b/custom-message")), 409, "INVALID_STATE")
                .andExpect(jsonPath("$.message").value("이미 끝난 할 일입니다."));
    }

    @Test
    @DisplayName("입력 검증에 실패하면 400 VALIDATION_ERROR이고 어느 필드인지 알려 준다")
    void validationError() throws Exception {
        ResultActions result = mockMvc.perform(post("/test/b/titles")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"\"}"));

        expectError(result, 400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"))
                // 항목은 field와 reason 두 필드만 가진다(openapi: additionalProperties=false)
                .andExpect(jsonPath("$.fieldErrors[0]").value(aMapWithSize(2)))
                .andExpect(jsonPath("$.fieldErrors[0].reason").isNotEmpty());
    }

    @Test
    @DisplayName("깨진 JSON은 500이 아니라 400 VALIDATION_ERROR이고 보낸 원문을 되돌려 주거나 로그에 남기지 않는다")
    void malformedJson(CapturedOutput output) throws Exception {
        // 따옴표가 아닌 글자가 와서 파싱 오류가 난다. 파서의 오류 메시지에는 이 글자가 담긴다
        ResultActions result = mockMvc.perform(post("/test/b/titles")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\": secretOriginal}"));

        expectError(result, 400, "VALIDATION_ERROR");
        assertThat(body(result)).doesNotContain("secretOriginal");
        assertThat(output.getAll()).doesNotContain("secretOriginal");
    }

    @Test
    @DisplayName("숫자 자리의 경로 변수에 문자가 오면 400 VALIDATION_ERROR이다")
    void pathVariableTypeMismatch() throws Exception {
        expectError(mockMvc.perform(get("/test/b/items/abc")), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("동시 수정으로 낙관적 잠금이 실패하면 409 VERSION_CONFLICT이다")
    void optimisticLock() throws Exception {
        expectError(mockMvc.perform(get("/test/b/optimistic-lock")), 409, "VERSION_CONFLICT");
    }

    @Test
    @DisplayName("예상하지 못한 예외는 500 INTERNAL_ERROR이고 예외 메시지를 응답과 로그에 남기지 않는다")
    void unexpectedError(CapturedOutput output) throws Exception {
        ResultActions result = mockMvc.perform(get("/test/b/unexpected"));

        expectError(result, 500, "INTERNAL_ERROR");
        // 예외 메시지와 원인 예외 메시지에는 고충 원문이 섞일 수 있다. 스택도 노출하지 않는다
        assertThat(body(result))
                .doesNotContain("비밀 원문", "비밀 원인 원문", "RuntimeException", "BScopeTestController");
        assertThat(output.getAll()).doesNotContain("비밀 원문", "비밀 원인 원문");
        // 대신 원인을 추적할 수 있게 예외 타입, 발생 위치, requestId는 로그에 남아야 한다
        String requestId = JsonPath.read(body(result), "$.requestId");
        assertThat(output.getAll()).contains("RuntimeException", "BScopeTestController", requestId);
    }

    // ------------------------------------------------------------------ 요청 값 누락과 제약 위반

    // 클라이언트 실수가 500이 되면 프런트가 재시도만 반복하고, 서버 장애로 오인한다
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "/test/b/required-param",
            "/test/b/required-header"
    })
    @DisplayName("필수 요청 파라미터나 헤더가 빠지면 400 VALIDATION_ERROR이다")
    void missingRequiredValue(String path) throws Exception {
        expectError(mockMvc.perform(get(path)), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("필수 파일 파트가 빠지면 400 VALIDATION_ERROR이다")
    void missingRequiredPart() throws Exception {
        expectError(mockMvc.perform(multipart("/test/b/upload")), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("파라미터 제약을 어기면 400 VALIDATION_ERROR이고 요청에 쓴 이름으로 알려 준다")
    void parameterConstraintViolation() throws Exception {
        expectError(mockMvc.perform(get("/test/b/page").param("pageSize", "101")), 400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.fieldErrors[0].field").value("pageSize"))
                .andExpect(jsonPath("$.fieldErrors[0]").value(aMapWithSize(2)))
                .andExpect(jsonPath("$.fieldErrors[0].reason").isNotEmpty());
    }

    @Test
    @DisplayName("파라미터 제약이 있는 메서드에서 본문 검증에 실패해도 본문의 필드 이름을 알려 준다")
    void bodyViolationWithParameterConstraint() throws Exception {
        ResultActions result = mockMvc.perform(post("/test/b/titles-with-count")
                .param("count", "1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"\"}"));

        expectError(result, 400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"));
    }

    // 바인딩 실패의 기본 메시지에는 보낸 값과 자바 타입 이름이 들어 있다
    @Test
    @DisplayName("쿼리 객체의 형식이 틀리면 400이고 보낸 값과 내부 타입 이름을 되돌려 주지 않는다")
    void bindingFailure() throws Exception {
        ResultActions result = mockMvc.perform(get("/test/b/search").param("page", "secretValue"));

        expectError(result, 400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));
        assertThat(body(result)).doesNotContain("secretValue", "java.lang");
    }

    // 요청을 고쳐도 해결되지 않는 서버 코드의 잘못은 400으로 숨기지 않는다
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "/test/b/missing-path-variable",
            "/test/b/invalid-return"
    })
    @DisplayName("서버 코드의 잘못(없는 경로 변수, 반환값 제약 위반)은 500 INTERNAL_ERROR이다")
    void serverSideMistake(String path) throws Exception {
        expectError(mockMvc.perform(get(path)), 500, "INTERNAL_ERROR");
    }

    // 500/503은 requestId로 원인을 찾는다(API 명세 1절)
    @Test
    @DisplayName("5xx ApiException은 requestId와 예외 타입을 로그에 남긴다")
    void serverErrorApiExceptionLogged(CapturedOutput output) throws Exception {
        ResultActions result = mockMvc.perform(get("/test/b/unavailable"));

        expectError(result, 503, "DEPENDENCY_UNAVAILABLE");
        String requestId = JsonPath.read(body(result), "$.requestId");
        assertThat(output.getAll()).contains("ApiException", requestId);
    }

    // ------------------------------------------------------------------ 지원하지 않는 형식과 원인 예외

    // Content-Type(415)과 Accept(406) 문제는 요청을 고쳐야 하는 잘못이다. 명세 코드표에 415/406이 없어 400으로 답한다
    @Test
    @DisplayName("지원하지 않는 Content-Type의 본문은 400 VALIDATION_ERROR이다")
    void unsupportedContentType() throws Exception {
        expectError(mockMvc.perform(post("/test/b/titles")
                .contentType(MediaType.TEXT_PLAIN)
                .content("title")), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("만들 수 없는 응답 형식을 요구하면 400 VALIDATION_ERROR이다")
    void notAcceptable() throws Exception {
        expectError(mockMvc.perform(get("/test/b/ok").accept(MediaType.IMAGE_PNG)), 400, "VALIDATION_ERROR");
    }

    // 외부 의존성 장애는 원인 예외를 잃으면 추적할 수 없다. 원인의 메시지는 여전히 남기지 않는다
    @Test
    @DisplayName("원인을 담은 ApiException은 원인의 타입만 로그에 남기고 메시지는 남기지 않는다")
    void apiExceptionWithCause(CapturedOutput output) throws Exception {
        ResultActions result = mockMvc.perform(get("/test/b/unavailable-with-cause"));

        expectError(result, 503, "DEPENDENCY_UNAVAILABLE")
                .andExpect(jsonPath("$.message").value(ErrorCode.DEPENDENCY_UNAVAILABLE.defaultMessage()));
        assertThat(output.getAll()).contains("Caused by: java.lang.IllegalStateException", "BScopeTestController");
        assertThat(output.getAll()).doesNotContain("비밀 원인 원문");
        assertThat(body(result)).doesNotContain("비밀 원인 원문");
    }

    // openapi.json의 reason은 string이라 null을 내보내면 스키마를 어긴다
    @Test
    @DisplayName("검증 오류에 이유 문장이 없으면 고정 문구를 넣는다")
    void nullReason() throws Exception {
        ResultActions result = mockMvc.perform(post("/test/b/no-reason")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"a\"}"));

        expectError(result, 400, "VALIDATION_ERROR")
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"))
                .andExpect(jsonPath("$.fieldErrors[0].reason").value("올바르지 않은 값입니다."));
    }

    // ------------------------------------------------------------------ 요청 ID

    @Test
    @DisplayName("오류 응답의 requestId는 req_로 시작하고 X-Request-Id 헤더와 같다")
    void requestIdOnError() throws Exception {
        ResultActions result = mockMvc.perform(get("/test/b/followup-limit"))
                .andExpect(header().string("X-Request-Id", startsWith("req_")));

        String headerValue = result.andReturn().getResponse().getHeader("X-Request-Id");
        result.andExpect(jsonPath("$.requestId").value(headerValue));
    }

    @Test
    @DisplayName("성공 응답에도 X-Request-Id가 붙고 요청마다 다르다")
    void requestIdOnSuccess() throws Exception {
        String first = mockMvc.perform(get("/test/b/ok"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", startsWith("req_")))
                .andReturn().getResponse().getHeader("X-Request-Id");
        String second = mockMvc.perform(get("/test/b/ok"))
                .andReturn().getResponse().getHeader("X-Request-Id");

        assertThat(second).isNotEqualTo(first);
    }

    @Test
    @DisplayName("클라이언트가 보낸 X-Request-Id는 쓰지 않고 서버가 새로 만든다")
    void clientRequestIdIgnored() throws Exception {
        mockMvc.perform(get("/test/b/followup-limit").header("X-Request-Id", "req_client_value"))
                .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.not("req_client_value")))
                .andExpect(jsonPath("$.requestId").value(org.hamcrest.Matchers.not("req_client_value")));
    }

    // ------------------------------------------------------------------ 적용 범위

    @Test
    @DisplayName("B 패키지 밖 컨트롤러의 예외에는 이 오류 처리를 적용하지 않는다")
    void notAppliedOutsideB() {
        // 처리기가 잡지 않으면 MockMvc는 예외를 ServletException에 감싸 그대로 던진다
        assertThatThrownBy(() -> mockMvc.perform(get("/test/outside/api-error")))
                .isInstanceOf(ServletException.class)
                .hasCauseInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("B 패키지 밖 컨트롤러의 응답에는 X-Request-Id를 붙이지 않는다")
    void noRequestIdOutsideB() throws Exception {
        mockMvc.perform(get("/test/outside/ok"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-Request-Id"));
    }

    // 대상 패키지가 늘면 A 컨트롤러의 동작이 바뀌고, 빠지면 B 컨트롤러가 공통 오류 형식을 잃는다
    @Test
    @DisplayName("오류 처리 대상은 B가 만든 여섯 패키지뿐이다")
    void basePackages() {
        RestControllerAdvice advice = BApiExceptionHandler.class.getAnnotation(RestControllerAdvice.class);

        assertThat(advice.basePackages()).containsExactlyInAnyOrder(
                "com.teamplemate.task",
                "com.teamplemate.conversation",
                "com.teamplemate.complaint",
                "com.teamplemate.vote",
                "com.teamplemate.report",
                "com.teamplemate.agentrun",
                "com.teamplemate.meeting");
    }

    // ------------------------------------------------------------------ 도우미

    /**
     * 모든 오류 응답이 지켜야 하는 형식을 확인한다.
     * openapi.json의 Error 스키마는 additionalProperties=false라서 필드가 정확히 네 개여야 한다.
     */
    private static ResultActions expectError(ResultActions result, int expectedStatus, String code)
            throws Exception {
        return result
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$").value(aMapWithSize(4)))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.requestId").value(startsWith("req_")))
                .andExpect(jsonPath("$.fieldErrors").isArray());
    }

    // 응답 본문을 UTF-8로 읽는다. 지정하지 않으면 한글이 깨져 doesNotContain 검사가 무의미해진다
    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // B 패키지(task, conversation, complaint, report, agentrun)가 아닌 shared.error에 있는 컨트롤러.
    // A 도메인 컨트롤러를 흉내 낸다. 테스트 클래스의 중첩 클래스라 @SpringBootTest 스캔에서 제외된다
    @RestController
    static class OutsideBController {

        @GetMapping("/test/outside/api-error")
        void apiError() {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }

        @GetMapping("/test/outside/ok")
        String ok() {
            return "ok";
        }
    }
}
