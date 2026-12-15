package com.teamplemate.user.dto;

import com.teamplemate.shared.error.AuthException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public record ProfilePatch(String nickname, List<String> skills, Boolean notificationEnabled) {
    private static final Set<String> FIELDS = Set.of("nickname", "skills", "notificationEnabled");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public static ProfilePatch parse(String raw) {
        if (raw == null || raw.isBlank()) throw invalid();
        JsonNode body;
        try {
            body = JSON.readTree(raw);
        } catch (JacksonException ex) {
            throw invalid();
        }
        if (body == null || !body.isObject()) throw invalid();
        for (String field : body.propertyNames()) {
            if (!FIELDS.contains(field) || body.get(field).isNull()) throw invalid();
        }
        if (body.size() == 0) throw invalid();

        String nickname = null;
        if (body.has("nickname")) {
            JsonNode value = body.get("nickname");
            if (!value.isString()) throw invalid();
            nickname = value.asString().strip();
            int length = nickname.codePointCount(0, nickname.length());
            if (length < 2 || length > 10 || nickname.codePoints().anyMatch(Character::isISOControl)) {
                throw invalid();
            }
        }

        List<String> skills = null;
        if (body.has("skills")) {
            JsonNode value = body.get("skills");
            if (!value.isArray()) throw invalid();
            skills = new ArrayList<>();
            Set<String> unique = new HashSet<>();
            for (JsonNode item : value) {
                if (!item.isString()) throw invalid();
                String skill = item.asString().strip();
                int length = skill.codePointCount(0, skill.length());
                if (length < 1 || length > 50 || skill.codePoints().anyMatch(Character::isISOControl)
                        || !unique.add(skill)) {
                    throw invalid();
                }
                skills.add(skill);
            }
            skills = List.copyOf(skills);
        }

        Boolean notificationEnabled = null;
        if (body.has("notificationEnabled")) {
            JsonNode value = body.get("notificationEnabled");
            if (!value.isBoolean()) throw invalid();
            notificationEnabled = value.asBoolean();
        }
        return new ProfilePatch(nickname, skills, notificationEnabled);
    }

    private static AuthException invalid() {
        return AuthException.validation();
    }
}
