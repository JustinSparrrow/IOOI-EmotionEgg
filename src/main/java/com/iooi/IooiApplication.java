package com.iooi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * IOOI 情绪蛋（Java Multi-Agent 后端）启动入口。
 */
@SpringBootApplication
@EnableScheduling
public class IooiApplication {

    public static void main(String[] args) {
        SpringApplication.run(IooiApplication.class, args);
    }

}
