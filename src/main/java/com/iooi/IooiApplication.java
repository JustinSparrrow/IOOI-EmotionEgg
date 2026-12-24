package com.iooi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class IooiApplication {

    public static void main(String[] args) {
        SpringApplication.run(IooiApplication.class, args);
    }

}
