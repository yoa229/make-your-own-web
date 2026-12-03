package com.loom.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class SpaController {
    @GetMapping({
            "/", "/center", "/sites", "/sites/{id}",
            "/studio/{id}", "/agents", "/settings",
            "/admin", "/admin/**", "/login", "/magic"
    })
    public String index() {
        return "forward:/index.html";
    }
}
