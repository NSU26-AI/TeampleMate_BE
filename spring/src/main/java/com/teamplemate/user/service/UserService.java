package com.teamplemate.user.service;

import com.teamplemate.shared.error.AuthException;
import com.teamplemate.user.dto.ProfileResponse;
import com.teamplemate.user.entity.User;
import com.teamplemate.user.repository.UserRepository;
import java.time.Clock;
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
    private void ensureActive(User user) { if (!user.active()) throw AuthException.unauthorized(); }
    private String initialNickname(String nickname) {
        if (nickname == null) return "카카오사용자";
        String clean = nickname.strip();
        int length = clean.codePointCount(0, clean.length());
        if (length < 2 || length > 10 || clean.codePoints().anyMatch(Character::isISOControl)) return "카카오사용자";
        return clean;
    }
}
