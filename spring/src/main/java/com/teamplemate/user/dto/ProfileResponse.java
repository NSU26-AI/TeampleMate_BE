package com.teamplemate.user.dto;

import java.util.List;

public record ProfileResponse(String id, String nickname, List<String> skills, boolean notificationEnabled) {}
