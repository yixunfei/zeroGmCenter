package com.gmweb.openapiimport;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * parse 端点限额接线（D06 §3.1）：`openapi.import.max-bytes`，默认 2 MiB，允许 64 KiB–8 MiB；
 * 越界启动即失败（fail fast）。限额对象复用解析核心的 {@link OpenApiParseLimits} 安全默认，
 * 其余限额项不在本片开放配置。
 */
@Configuration
public class OpenApiImportLimitsConfig {

    @Bean
    public OpenApiParseLimits openApiParseLimits(
            @Value("${openapi.import.max-bytes:" + OpenApiParseLimits.DEFAULT_MAX_BYTES + "}") int maxBytes) {
        return OpenApiParseLimits.builder().maxBytes(maxBytes).build();
    }
}
