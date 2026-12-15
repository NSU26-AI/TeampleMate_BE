package com.teamplemate.user.service;

import com.teamplemate.shared.error.AuthException;
import com.teamplemate.user.dto.ProfilePatch;
import com.teamplemate.user.dto.ProfileResponse;
import com.teamplemate.user.entity.User;
import com.teamplemate.user.repository.UserRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private final UserRepository users;
    private final Clock clock;
    public UserService(UserRepository users, Clock clock) { this.users = users; this.clock = clock; }
    @Transactional
    public long signIn(String subject, String nickname) {
        users.insertIfAbsent(subject, initialNickname(nickname), clock.instant());
        User user = users.findByKakaoSubject(subject).orElseThrow(AuthException::unauthorized);
        ensureActive(user);
        return user.id();
    }
    @Transactional(readOnly = true)
    public void requireActive(long id) { ensureActive(users.findById(id).orElseThrow(AuthException::unauthorized)); }
    @Transactional(readOnly = true)
    public ProfileResponse profile(long id) {
        User user = users.findById(id).orElseThrow(AuthException::unauthorized);
        ensureActive(user);
        return new ProfileResponse(user.id().toString(), user.nickname(), users.findSkillKeys(id), user.notificationEnabled());
    }
    @Transactional
    public ProfileResponse patchProfile(long id, ProfilePatch patch) {
        User user = users.findById(id).orElseThrow(AuthException::unauthorized);
        ensureActive(user);
        user.updateProfile(patch.nickname(), patch.notificationEnabled(), clock.instant());
        if (patch.skills() != null) {
            users.deleteSkills(id);
            for (String skill : patch.skills()) users.insertSkill(id, skill);
        }
        try {
            users.flush();
        } catch (OptimisticLockingFailureException ex) {
            throw AuthException.versionConflict();
        }
        return new ProfileResponse(user.id().toString(), user.nickname(), users.findSkillKeys(id),
                user.notificationEnabled());
    }
    @Transactional(readOnly = true)
    public Map<Long, List<String>> activeSkills(Collection<Long> userIds) {
        if (userIds.isEmpty()) return Map.of();
        Map<Long, List<String>> result = new LinkedHashMap<>();
        for (var row : users.findActiveSkillRows(userIds)) {
            var keys = result.computeIfAbsent(row.getUserId(), ignored -> new ArrayList<>());
            if (row.getSkillKey() != null) keys.add(row.getSkillKey());
        }
        result.replaceAll((id, keys) -> List.copyOf(keys));
        return Map.copyOf(result);
    }
    private void ensureActive(User user) { if (!user.active()) throw AuthException.unauthorized(); }
    private String initialNickname(String nickname) {
        if (nickname == null) return "카카오사용자";
        String clean = nickname.strip();
        int length = clean.codePointCount(0, clean.length());
        if (length < 2 || length > 10 || clean.codePoints().anyMatch(Character::isISOControl)) return "카카오사용자";
        return clean;
    }
}
