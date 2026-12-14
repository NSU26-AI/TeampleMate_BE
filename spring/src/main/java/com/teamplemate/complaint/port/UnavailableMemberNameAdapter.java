/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 팀원 이름은 A의 방 서비스에서 와야 한다. 아직 없으므로 503으로 알린다.
 * 빈 목록을 돌려주지 않는 이유: "이름이 하나도 없다"로 읽혀 이름이 섞인 문구가 검사를 통과한다(CLAUDE.md 7절).
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class UnavailableMemberNameAdapter implements MemberNamePort {

    @Override
    public List<String> findAllNames(long roomId) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
