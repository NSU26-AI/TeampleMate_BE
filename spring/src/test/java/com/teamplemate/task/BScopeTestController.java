/*
 * B 오류 처리(BApiExceptionHandler)를 확인하기 위한 시험용 컨트롤러.
 * BApiExceptionHandlerTest만 쓴다. 각 주소는 오류 상황 하나를 일부러 만든다.
 *
 * 패키지가 com.teamplemate.task인 이유: 오류 처리기는 B 패키지의 컨트롤러에만 적용되므로
 * "B 컨트롤러"를 흉내 내려면 B 패키지 안에 있어야 한다.
 */
package com.teamplemate.task;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.Errors;
import org.springframework.validation.Validator;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

// @TestComponent: @SpringBootTest(DatabaseFoundationTest 등)의 컴포넌트 스캔에서 제외시킨다.
// 없으면 최상위 클래스인 이 컨트롤러가 실제 애플리케이션 컨텍스트에 등록된다.
@TestComponent
@RestController
@RequestMapping("/test/b")
public class BScopeTestController {

    /** 입력 검증 실패를 만들기 위한 요청 본문. title이 비어 있으면 거절되어야 한다. */
    public record TitleRequest(@NotBlank String title) {
    }

    // 성공 응답에도 X-Request-Id가 붙는지 확인하는 주소
    @GetMapping("/ok")
    public Map<String, String> ok() {
        return Map.of("result", "ok");
    }

    // B 서비스가 규칙 위반(하루 1회 팔로업 초과)을 알리는 상황
    @GetMapping("/followup-limit")
    public void followupLimit() {
        throw new ApiException(ErrorCode.FOLLOWUP_LIMIT);
    }

    // 기본 메시지 대신 상황에 맞는 메시지를 지정한 상황
    @GetMapping("/custom-message")
    public void customMessage() {
        throw new ApiException(ErrorCode.INVALID_STATE, "이미 끝난 할 일입니다.");
    }

    @PostMapping("/titles")
    public Map<String, String> createTitle(@Valid @RequestBody TitleRequest request) {
        return Map.of("title", request.title());
    }

    // 숫자(Long) 자리에 문자가 들어오는 상황을 만든다
    @GetMapping("/items/{id}")
    public Map<String, Long> item(@PathVariable("id") Long id) {
        return Map.of("id", id);
    }

    // 두 사람이 같은 자원을 동시에 고쳐 JPA 낙관적 잠금이 실패한 상황
    @GetMapping("/optimistic-lock")
    public void optimisticLock() {
        throw new ObjectOptimisticLockingFailureException("Task", 1L);
    }

    // 예상하지 못한 예외. 메시지(원인 예외 메시지 포함)에 고충 원문 같은 민감한 글이 섞였다고 가정한다
    @GetMapping("/unexpected")
    public void unexpected() {
        throw new RuntimeException("비밀 원문", new IllegalStateException("비밀 원인 원문"));
    }

    // 필수 쿼리 파라미터를 빠뜨리는 상황
    @GetMapping("/required-param")
    public void requiredParam(@RequestParam("keyword") String keyword) {
    }

    // 필수 헤더(POST 생성의 Idempotency-Key)를 빠뜨리는 상황
    @GetMapping("/required-header")
    public void requiredHeader(@RequestHeader("Idempotency-Key") String key) {
    }

    // 필수 파일 파트를 빠뜨리는 상황
    @PostMapping("/upload")
    public void upload(@RequestParam("file") MultipartFile file) {
    }

    // 파라미터 제약 위반. 요청의 이름(pageSize)과 자바 변수 이름(size)을 일부러 다르게 둔다
    @GetMapping("/page")
    public void page(@RequestParam("pageSize") @Max(100) int size) {
    }

    // 파라미터 제약과 @Valid 본문이 함께 있으면 본문 오류도 HandlerMethodValidationException으로 온다
    @PostMapping("/titles-with-count")
    public void createTitles(@RequestParam("count") @Min(1) int count,
                             @Valid @RequestBody TitleRequest request) {
    }

    /** 쿼리 파라미터를 객체로 받는 조건. 숫자 자리에 문자가 오면 바인딩에 실패한다. */
    public record SearchCondition(Integer page) {
    }

    @GetMapping("/search")
    public void search(@Valid SearchCondition condition) {
    }

    // 아래 둘은 요청이 아니라 서버 코드의 잘못이므로 500이어야 한다
    // 1) 주소에 없는 경로 변수를 선언한 실수
    @GetMapping("/missing-path-variable")
    public void missingPathVariable(@PathVariable("nope") Long nope) {
    }

    // 2) 서버가 만든 반환값이 제약을 어긴 실수
    @GetMapping("/invalid-return")
    @NotBlank
    public String invalidReturn() {
        return "";
    }

    // 외부 의존성 호출이 실패해 원인 예외를 담아 알리는 상황
    @GetMapping("/unavailable-with-cause")
    public void unavailableWithCause() {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE, new IllegalStateException("비밀 원인 원문"));
    }

    /** 이유 문장 없이 거절하는 검증을 만들기 위한 요청 본문. */
    public record NoReasonRequest(String title) {
    }

    // @InitBinder: 요청 객체를 검증하기 전에 검증기를 더한다. 이름을 지정해 NoReasonRequest에만 적용한다
    @InitBinder("noReasonRequest")
    void addNoReasonValidator(WebDataBinder binder) {
        binder.addValidators(new Validator() {
            @Override
            public boolean supports(Class<?> type) {
                return NoReasonRequest.class.equals(type);
            }

            @Override
            public void validate(Object target, Errors errors) {
                // 기본 메시지 없이 코드만 남기면 getDefaultMessage()가 null이 된다
                errors.rejectValue("title", "rejected");
            }
        });
    }

    @PostMapping("/no-reason")
    public void noReason(@Valid @RequestBody NoReasonRequest request) {
    }

    // B 서비스가 외부 의존성(AI 서버 등) 장애를 알리는 상황
    @GetMapping("/unavailable")
    public void unavailable() {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
