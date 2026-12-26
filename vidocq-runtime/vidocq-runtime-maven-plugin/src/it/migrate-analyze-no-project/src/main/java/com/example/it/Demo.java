package com.example.it;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class Demo {

    @GetMapping("/hello")
    String hello() {
        return "hello";
    }

    // No Vidocq counterpart yet: a blocker.
    @Scheduled(fixedRate = 1000)
    void tick() {
    }
}
