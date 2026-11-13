package com.gridpulse.metering;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(MeteringProperties.class)
public class MeteringApplication {
    public static void main(String[] args) {
        SpringApplication.run(MeteringApplication.class, args);
    }
}
