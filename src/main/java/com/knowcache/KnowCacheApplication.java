package com.knowcache;

import com.knowcache.config.KnowCacheProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(KnowCacheProperties.class)
public class KnowCacheApplication {

    public static void main(String[] args) {
        SpringApplication.run(KnowCacheApplication.class, args);
    }
}
