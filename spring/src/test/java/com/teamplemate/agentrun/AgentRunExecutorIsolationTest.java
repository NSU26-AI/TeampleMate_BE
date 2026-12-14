/*
 * agentRunExecutor가 기본 실행기를 대신하지 않음을 고정한다(이슈 #34 수정 라운드).
 * 막으려는 것: 실행기 빈이 하나뿐이라 Boot의 기본 applicationTaskExecutor가 물러나, qualifier 없는 @Async(예: 푸시)가
 * 2스레드짜리 AI 실행 풀에서 돌아 AI 실행과 풀을 나눠 쓰는 일.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Async;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class, AgentRunExecutorIsolationTest.PlainAsyncConfig.class})
class AgentRunExecutorIsolationTest {

    static class PlainAsync {
        // 실행기를 지정하지 않은 @Async
        @Async
        public CompletableFuture<String> threadName() {
            return CompletableFuture.completedFuture(Thread.currentThread().getName());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class PlainAsyncConfig {
        @Bean
        PlainAsync plainAsync() {
            return new PlainAsync();
        }
    }

    @Autowired
    PlainAsync plainAsync;

    @Test
    @DisplayName("qualifier 없는 @Async는 agentRunExecutor 스레드에서 실행되지 않는다")
    void plainAsyncDoesNotUseAgentRunPool() throws Exception {
        String name = plainAsync.threadName().get();

        assertThat(name).isNotBlank().doesNotStartWith("agent-run-");
    }
}
