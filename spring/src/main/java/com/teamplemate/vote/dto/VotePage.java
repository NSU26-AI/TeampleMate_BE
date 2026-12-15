/* openapi VotePage. */
package com.teamplemate.vote.dto;

import com.teamplemate.shared.dto.VoteResponse;
import java.util.List;

public record VotePage(List<VoteResponse> items, String nextCursor) {
}
