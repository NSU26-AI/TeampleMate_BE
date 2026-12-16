/*
 * POST /api/v1/rooms/{roomId}/demo/next 데모 "다음 상황으로"(이슈 #149, openapi에 없는 신규 주소). 권한은 A089와 같은 OWNER_DEMO다.
 *
 * 운영 feature flag: teamplemate.demo.enabled=true일 때만 빈이 된다. 기본 false라 운영에서는 이 주소가 없어 404다.
 * 본문은 없다. Idempotency-Key는 필수이며 같은 키 재요청은 저장된 응답을 그대로 돌려준다.
 */
package com.teamplemate.agentrun.controller;

import com.teamplemate.agentrun.dto.DemoNextResult;
import com.teamplemate.agentrun.service.DemoAdvanceService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/demo")
@ConditionalOnProperty(name = "teamplemate.demo.enabled", havingValue = "true")
public class DemoNextController {

    private final DemoAdvanceService demo;

    public DemoNextController(DemoAdvanceService demo) {
        this.demo = demo;
    }

    @PostMapping("/next")
    public ResponseEntity<DemoNextResult> next(@PathVariable String roomId,
            @RequestHeader("Idempotency-Key") String key) {
        var response = demo.next(roomId, key);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
