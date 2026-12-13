/* 메시지 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Message;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MessageRepository extends JpaRepository<Message, Long> {
}
