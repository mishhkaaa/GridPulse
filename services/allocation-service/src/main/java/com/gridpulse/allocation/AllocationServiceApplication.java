package com.gridpulse.allocation;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
// PolicyRepository is declared as a NESTED interface of PolicyService; Spring Data skips nested repositories unless told otherwise
// (without this the service cannot start: "required a bean of type PolicyService$PolicyRepository").
@org.springframework.data.jpa.repository.config.EnableJpaRepositories(considerNestedRepositories = true)
public class AllocationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AllocationServiceApplication.class, args);
    }
}
