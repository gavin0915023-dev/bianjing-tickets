package com.scenic.ticketing;

import com.scenic.ticketing.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(AppProperties.class)
public class ScenicTicketingApplication {

    public static void main(String[] args) {
        SpringApplication.run(ScenicTicketingApplication.class, args);
    }
}
