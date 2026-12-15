/* .ics 작성기의 형식(CRLF, UTC, 이스케이프, 75옥텟 접기)을 DB 없이 확인한다. */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.meeting.service.IcsCalendar;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IcsCalendarTest {

    private static final Instant STAMP = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:30:00Z");

    private static String render(String location, List<String> agenda) {
        return IcsCalendar.render("meeting-7@teamplemate", "팀플 회의", STAMP, STARTS, ENDS, 4, location, agenda);
    }

    @Test
    @DisplayName("모든 줄은 CRLF로 끝나고 VCALENDAR·VEVENT로 감싼다")
    void linesEndWithCrlf() {
        String ics = render("강의실 3", List.of("발표 순서"));

        assertThat(ics).startsWith("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n").endsWith("END:VEVENT\r\nEND:VCALENDAR\r\n");
        assertThat(ics.replace("\r\n", "")).doesNotContain("\n").doesNotContain("\r");
    }

    @Test
    @DisplayName("시작·종료 시각은 UTC(Z)로 쓴다")
    void timesAreUtc() {
        String ics = render(null, List.of());

        assertThat(ics).contains("DTSTART:20261216T010000Z\r\n").contains("DTEND:20261216T023000Z\r\n")
                .contains("DTSTAMP:20261215T000000Z\r\n").contains("UID:meeting-7@teamplemate\r\n");
    }

    @Test
    @DisplayName("안건은 DESCRIPTION에 번호를 붙여 넣고 줄바꿈은 \\n으로 이스케이프한다")
    void agendaInDescription() {
        String ics = render(null, List.of("발표 순서", "역할 분담"));

        assertThat(ics).contains("DESCRIPTION:안건\\n1. 발표 순서\\n2. 역할 분담\r\n");
    }

    @Test
    @DisplayName("역슬래시·세미콜론·쉼표·줄바꿈은 이스케이프한다")
    void textIsEscaped() {
        String ics = render("A동;3층, 301호\\뒤\n옆", List.of());

        assertThat(ics).contains("LOCATION:A동\\;3층\\, 301호\\\\뒤\\n옆\r\n");
    }

    @Test
    @DisplayName("장소가 없거나 안건이 없으면 해당 줄을 쓰지 않는다")
    void optionalLinesAreOmitted() {
        String ics = render(" ", List.of());

        assertThat(ics).doesNotContain("LOCATION").doesNotContain("DESCRIPTION");
    }

    @Test
    @DisplayName("긴 줄은 75옥텟을 넘지 않게 접고, 한글 글자를 가운데서 자르지 않으며, 펴면 원문과 같다")
    void longLinesAreFolded() {
        String longLocation = "가".repeat(60);

        String ics = render(longLocation, List.of());

        for (String line : ics.split("\r\n")) {
            assertThat(line.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(75);
        }
        // 접힌 줄은 CRLF + 공백으로 이어진다. 그것을 없애면 원래 한 줄이 된다
        assertThat(ics).contains("\r\n ");
        assertThat(ics.replace("\r\n ", "")).contains("LOCATION:" + longLocation + "\r\n");
    }

    @Test
    @DisplayName("SEQUENCE에 회의 version을 쓴다")
    void sequenceIsMeetingVersion() {
        assertThat(render(null, List.of())).contains("SEQUENCE:4\r\n");
    }

    @Test
    @DisplayName("안건 문구에 줄바꿈과 속성 이름을 넣어도 별도 속성 줄이 생기지 않는다")
    void newlineInjectionDoesNotCreateProperty() {
        String ics = render("강의실\r\nATTENDEE:evil", List.of("발표\r\nATTENDEE:evil", "역할\nORGANIZER:evil"));

        for (String line : ics.split("\r\n")) {
            assertThat(line).doesNotStartWith("ATTENDEE").doesNotStartWith("ORGANIZER");
        }
        assertThat(ics).contains("LOCATION:강의실\\nATTENDEE:evil\r\n");
    }
}
