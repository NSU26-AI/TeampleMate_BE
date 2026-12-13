/*
 * B 도메인 엔티티의 공통 부모. ID와 생성·수정 시각(ERD 공통 컬럼)을 한곳에서 관리한다.
 * 각 엔티티가 상속하고, 직접 부르는 곳은 없다.
 */
package com.teamplemate.shared.entity;

import jakarta.persistence.Column;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

// @MappedSuperclass: 테이블은 따로 없고, 상속한 엔티티의 테이블에 아래 컬럼이 들어간다
@MappedSuperclass
public abstract class BaseEntity {

    // IDENTITY: DB의 "generated always as identity"가 번호를 매긴다. 저장 전에는 null이다
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 아래 두 값은 "행이 언제 저장됐나"를 남기는 감사용 시각이라 Hibernate가 서버 시계로 채운다.
    // 업무 규칙에 쓰는 시각(제안, 응답, 완료, 이력)은 데모 시간 이동(F-17)을 따라야 하므로
    // 각 엔티티의 별도 컬럼에 호출자가 넘긴 값을 저장한다.
    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /**
     * 자기 컬럼은 그대로인데 "바뀐 것"으로 표시해야 할 때 쓴다.
     * 값이 달라지면 Hibernate가 UPDATE를 보낸다. 저장되는 값은 {@code @UpdateTimestamp}가 다시 채운다.
     */
    protected void markUpdated(Instant at) {
        this.updatedAt = at;
    }
}
