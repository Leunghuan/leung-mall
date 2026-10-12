package com.leung;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@EnableAspectJAutoProxy(exposeProxy = true)
@MapperScan("com.leung.mapper")
@SpringBootApplication
public class LeungMallApplication {

    public static void main(String[] args) {
        SpringApplication.run(LeungMallApplication.class, args);
    }

}
