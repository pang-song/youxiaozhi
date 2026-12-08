package com.knowcache.service;

import jakarta.servlet.MultipartConfigElement;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * multipart 上传限额（F04：≤20MB，.txt/.md/.pdf）。
 *
 * <p>{@code application.yml} 不归 W2c 所有，故在此以 Bean 方式覆盖 Spring Boot 默认值
 * （默认单文件仅 1MB，会把合规的 20MB 内文件误杀）。
 * Spring Boot 的 {@code MultipartAutoConfiguration.multipartConfigElement()}
 * 是 {@code @ConditionalOnMissingBean}，本 Bean 会被直接采用；
 * 超限请求由 GlobalExceptionHandler 统一映射为 41300。</p>
 *
 * <p>限额留 1MB 余量给 multipart 头部，精确的 20MB 判定由
 * {@link UploadService} 在业务层完成（错误信息更具体）。</p>
 */
@Configuration
public class UploadMultipartConfig {

    private static final long MB = 1024L * 1024L;

    @Bean
    public MultipartConfigElement multipartConfigElement() {
        return new MultipartConfigElement(
                System.getProperty("java.io.tmpdir") + "/knowcache-multipart",
                20 * MB + MB / 2,
                21 * MB + MB / 2,
                512 * 1024);
    }
}
