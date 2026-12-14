/*
 * A089 POST /api/v1/rooms/{roomId}/demo/advance 데모 시간 이동(OWNER_DEMO).
 *
 * 운영 feature flag: teamplemate.demo.enabled=true일 때만 빈이 된다. 기본 false라 운영에서는 이 주소가 없어 404다.
 * 본문은 JsonNode로 받아 서비스가 방장 -> 데모 방 -> days 순서로 검사하게 한다(형식 오류가 권한 오류보다 먼저 나가지 않도록).
 * 본문이 비어 있으면 body는 null이고 서비스가 400으로 거절한다.
 */
package com.teamplemate.agentrun.controller;

import com.teamplemate.agentrun.dto.DemoResult;
import com.teamplemate.agentrun.service.DemoAdvanceService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/demo")
@ConditionalOnProperty(name = "teamplemate.demo.enabled", havingValue = "true")
public class DemoAdvanceController {

    private final DemoAdvanceService demo;

    public DemoAdvanceController(DemoAdvanceService demo) {
        this.demo = demo;
    }

    @PostMapping("/advance")
    public ResponseEntity<DemoResult> advance(@PathVariable String roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody(required = false) JsonNode body) {
        var response = demo.advance(roomId, body, key);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
