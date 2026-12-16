/*
 * A089 운영 feature flag 기본 OFF 확인(이슈 #64 작업 3).
 * 기준: API A089 "운영 feature flag 기본 OFF", PRD F-17 "데모 방에서만 보이고 일반 방에서는 숨겨진다".
 *
 * teamplemate.demo.enabled를 지정하지 않은 기본 환경에서는 데모 방의 방장이 요청해도 404여야 하고,
 * 시각과 실행에 아무 변화가 없어야 한다. 이 테스트는 플래그를 일부러 설정하지 않는다(기본값이 false인지 확인).
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class DemoAdvanceDisabledTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired com.teamplemate.shared.port.DemoClockPort demoClock;

    @Test
    @DisplayName("플래그가 꺼진(기본) 환경에서는 데모 방의 방장도 404이고, 시각과 실행에 변화가 없다")
    void 플래그_OFF면_404() throws Exception {
        long owner = users.signIn("demo-off-" + UUID.randomUUID(), "데모테스트");
        long room = Long.parseLong(creation.create(owner, UUID.randomUUID().toString(), new RoomInput("데모 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
        Instant start = Instant.parse("2026-12-14T01:00:00Z");
        jdbc.update("UPDATE rooms SET is_demo = true, demo_clock_at = ? WHERE id = ?", Timestamp.from(start), room);

        mvc.perform(post("/api/v1/rooms/{roomId}/demo/advance", room)
                        .header("Authorization", "Bearer " + tokens.issue(owner).accessToken())
                        .header("Idempotency-Key", "off")
                        .contentType("application/json").content("{\"days\":3}"))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT demo_clock_at FROM rooms WHERE id = ?", Timestamp.class, room).toInstant())
                .isEqualTo(start);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE room_id = ?", Integer.class, room))
                .isZero();
    }

    @Test
    @DisplayName("플래그가 꺼진 환경에서는 /demo/next도 404이고, 기동 이니셜라이저 빈이 없으며, 일반 방은 데모로 취급하지 않는다(이슈 #149)")
    void 플래그_OFF면_next도_없고_일반_방은_데모가_아니다() throws Exception {
        long owner = users.signIn("demo-off2-" + UUID.randomUUID(), "데모테스트");
        long room = Long.parseLong(creation.create(owner, UUID.randomUUID().toString(), new RoomInput("일반 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());

        mvc.perform(post("/api/v1/rooms/{roomId}/demo/next", room)
                        .header("Authorization", "Bearer " + tokens.issue(owner).accessToken())
                        .header("Idempotency-Key", "off-next"))
                .andExpect(status().isNotFound());

        assertThat(context.getBeansOfType(com.teamplemate.agentrun.service.DemoRoomsInitializer.class)).isEmpty();
        // 일반 방은 데모가 아니고 잠금·이동도 404다(플래그가 꺼져 있으면 is_demo=true인 방만 데모)
        assertThat(jdbc.queryForObject("SELECT is_demo FROM rooms WHERE id = ?", Boolean.class, room)).isFalse();
        assertThat(demoClock.isDemo(room)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> demoClock.moveTo(room, Instant.now()))
                .isInstanceOf(com.teamplemate.shared.error.ApiException.class);
    }
}
