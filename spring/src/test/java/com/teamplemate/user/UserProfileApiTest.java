package com.teamplemate.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class UserProfileApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens accessTokens;
    private long userId;
    private String accessToken;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE auth_sessions, user_skills, users RESTART IDENTITY CASCADE");
        userId = users.signIn("profile-patch-test", "소현");
        accessToken = accessTokens.issue(userId).accessToken();
    }

    @Test
    void patchesNicknameSkillsAndNotification() throws Exception {
        mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nickname\":\"새 이름\",\"skills\":[\"SPRING\",\"FIGMA\"],"
                                + "\"notificationEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("새 이름"))
                .andExpect(jsonPath("$.skills").isArray())
                .andExpect(jsonPath("$.notificationEnabled").value(false));

        mvc.perform(get("/api/v1/users/me").header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("새 이름"))
                .andExpect(jsonPath("$.skills[0]").value("FIGMA"))
                .andExpect(jsonPath("$.skills[1]").value("SPRING"))
                .andExpect(jsonPath("$.notificationEnabled").value(false));
        assertThat(users.activeSkills(Set.of(userId))).containsEntry(userId, java.util.List.of("FIGMA", "SPRING"));
        assertThat(jdbc.queryForObject("SELECT version FROM users WHERE id = ?", Integer.class, userId)).isEqualTo(2);
    }

    @Test
    void patchCanReplaceSkillsWithEmptyListAndCanUpdateOnlyOneField() throws Exception {
        users.patchProfile(userId, com.teamplemate.user.dto.ProfilePatch.parse(
                "{\"skills\":[\"SPRING\"]}"));

        mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"skills\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("소현"))
                .andExpect(jsonPath("$.skills").isEmpty())
                .andExpect(jsonPath("$.notificationEnabled").value(true));
    }

    @Test
    void rejectsInvalidFieldsAndDoesNotPersistThem() throws Exception {
        for (String body : new String[]{"", "{invalid", "{}", "{\"nickname\":\"A\"}",
                "{\"skills\":[\"SPRING\",\"SPRING\"]}", "{\"skills\":[\"\"]}",
                "{\"nickname\":null}", "{\"unknown\":true}", "{\"notificationEnabled\":\"false\"}"}) {
            mvc.perform(patch("/api/v1/users/me").header("Authorization", bearer())
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        mvc.perform(get("/api/v1/users/me").header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value("소현"))
                .andExpect(jsonPath("$.skills").isEmpty())
                .andExpect(jsonPath("$.notificationEnabled").value(true));
    }

    private String bearer() { return "Bearer " + accessToken; }
}
