package com.utkarshanand.engine;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(SandboxProperties.class)
public class CodeExecutionEngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(CodeExecutionEngineApplication.class, args);
    }
}