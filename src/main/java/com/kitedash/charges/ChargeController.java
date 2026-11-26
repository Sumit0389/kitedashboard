package com.kitedash.charges;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/charges")
public class ChargeController {
    private final ChargeService charges;

    public ChargeController(ChargeService charges) {
        this.charges = charges;
    }

    @GetMapping
    public ChargeService.View get() {
        return charges.view();
    }
}
