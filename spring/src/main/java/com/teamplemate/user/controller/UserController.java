package com.teamplemate.user.controller;

import com.teamplemate.user.dto.ProfileResponse;
import com.teamplemate.user.dto.ProfilePatch;
import com.teamplemate.user.service.UserService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users")
public class UserController {
    private final UserService users;
    public UserController(UserService users) { this.users = users; }
    @GetMapping("/me")
    public ProfileResponse me(@AuthenticationPrincipal Jwt jwt) { return users.profile(Long.parseLong(jwt.getSubject())); }
    @PatchMapping("/me")
    public ProfileResponse patchMe(@AuthenticationPrincipal Jwt jwt, @RequestBody(required = false) String body) {
        return users.patchProfile(Long.parseLong(jwt.getSubject()), ProfilePatch.parse(body));
    }
}
