/*
 * A089 요청 본문 DemoAdvance(openapi: days 1~7 정수 하나, 추가 필드 금지).
 * 컨트롤러는 형식 검사를 서비스의 순서(방장 -> 데모 방 -> days)에 맞추려고 원본 JSON을 서비스에 넘기므로
 * 이 record는 멱등 요청 해시용 값(days)을 담는 데 쓴다.
 */
package com.teamplemate.agentrun.dto;

public record DemoAdvance(int days) {
}
