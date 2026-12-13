/*
 * 내부 API 필터를 /internal/v1/* 에만 등록한다.
 */
package com.teamplemate.shared.security;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(InternalApiProperties.class)
public class InternalSecurityConfig {

    // FilterRegistrationBean: 필터를 어느 주소에 적용할지 지정해 서블릿 컨테이너에 등록한다
    @Bean
    FilterRegistrationBean<InternalServiceTokenFilter> internalServiceTokenFilter(InternalApiProperties properties,
            JsonMapper json) {
        FilterRegistrationBean<InternalServiceTokenFilter> registration =
                new FilterRegistrationBean<>(new InternalServiceTokenFilter(properties.serviceToken(), json));
        registration.addUrlPatterns("/internal/v1/*");
        return registration;
    }
}
