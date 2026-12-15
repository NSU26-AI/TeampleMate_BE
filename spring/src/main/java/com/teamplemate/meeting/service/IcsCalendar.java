/*
 * 캘린더 파일(.ics, RFC 5545) 작성기. 라이브러리 없이 문자열로 만든다. DB·Spring과 무관한 순수 Java다.
 *
 * 누가 부르나: CalendarService(A043).
 *
 * 지키는 규칙(RFC 5545 3.1, 3.3.5, 3.3.11):
 * - 줄 끝은 CRLF.
 * - 시각은 UTC "yyyyMMdd'T'HHmmss'Z'"로 쓴다. 방 timezone과 상관없이 같은 순간을 가리킨다.
 * - 텍스트 값은 \, ;, , 와 줄바꿈을 이스케이프한다.
 * - 한 줄은 75옥텟(UTF-8 바이트)을 넘지 않게 접는다. 접을 때 다음 줄은 공백 하나로 시작하고,
 *   한글 같은 여러 바이트 글자의 한가운데를 자르지 않는다.
 */
package com.teamplemate.meeting.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

public final class IcsCalendar {

    private static final String CRLF = "\r\n";
    private static final int MAX_OCTETS = 75;
    private static final DateTimeFormatter UTC_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private IcsCalendar() {
    }

    /**
     * 회의 하나를 담은 캘린더를 만든다.
     *
     * @param uid         이벤트 고유 ID. 같은 회의는 항상 같은 값이어야 다시 받아도 일정이 중복되지 않는다
     * @param stampedAt   파일을 만든 시각(DTSTAMP)
     * @param sequence    수정 번호(SEQUENCE). 회의 version을 쓴다
     * @param location    장소(없거나 비면 줄을 쓰지 않는다)
     * @param agendaItems 안건 문구(없으면 DESCRIPTION 줄을 쓰지 않는다)
     */
    public static String render(String uid, String summary, Instant stampedAt, Instant startsAt, Instant endsAt,
            int sequence, String location, List<String> agendaItems) {
        StringBuilder out = new StringBuilder();
        line(out, "BEGIN:VCALENDAR");
        line(out, "VERSION:2.0");
        line(out, "PRODID:-//TeampleMate//Meeting//KO");
        line(out, "CALSCALE:GREGORIAN");
        line(out, "METHOD:PUBLISH");
        line(out, "BEGIN:VEVENT");
        line(out, "UID:" + escape(uid));
        line(out, "DTSTAMP:" + UTC_STAMP.format(stampedAt));
        line(out, "DTSTART:" + UTC_STAMP.format(startsAt));
        line(out, "DTEND:" + UTC_STAMP.format(endsAt));
        // 같은 UID의 일정이 바뀌어 다시 받을 때 캘린더 앱이 새 것을 알아보도록 회의 version을 쓴다
        line(out, "SEQUENCE:" + sequence);
        line(out, "SUMMARY:" + escape(summary));
        if (location != null && !location.isBlank()) {
            line(out, "LOCATION:" + escape(location));
        }
        if (agendaItems != null && !agendaItems.isEmpty()) {
            StringBuilder description = new StringBuilder("안건");
            for (int i = 0; i < agendaItems.size(); i++) {
                description.append('\n').append(i + 1).append(". ").append(agendaItems.get(i));
            }
            line(out, "DESCRIPTION:" + escape(description.toString()));
        }
        line(out, "END:VEVENT");
        line(out, "END:VCALENDAR");
        return out.toString();
    }

    /** 텍스트 값 이스케이프. 역슬래시를 가장 먼저 바꿔야 뒤에서 넣은 역슬래시가 다시 바뀌지 않는다. */
    static String escape(String text) {
        return text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
                .replace("\r\n", "\\n").replace("\r", "\\n").replace("\n", "\\n");
    }

    /** 한 줄을 75옥텟 단위로 접어 CRLF와 함께 붙인다. */
    static void line(StringBuilder out, String content) {
        int octets = 0;
        for (int i = 0; i < content.length();) {
            int codePoint = content.codePointAt(i);
            int width = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (octets + width > MAX_OCTETS) {
                // 접힌 다음 줄은 공백 한 칸(1옥텟)으로 시작한다
                out.append(CRLF).append(' ');
                octets = 1;
            }
            out.appendCodePoint(codePoint);
            octets += width;
            i += Character.charCount(codePoint);
        }
        out.append(CRLF);
    }
}
