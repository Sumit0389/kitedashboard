package com.kitedash.premium;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/strategy/premium-drop")
public class PremiumDropController {
    private final PremiumDropService service;

    public PremiumDropController(PremiumDropService service) {
        this.service = service;
    }

    @GetMapping
    public PremiumDropService.View view() {
        return service.view();
    }

    /** The answer to "Run Premium Drop today?" (also the Run today switch). */
    @PostMapping("/today")
    public PremiumDropService.View today(@RequestBody PremiumDropService.TodayRequest body) {
        return service.answer(body);
    }

    @PutMapping("/settings")
    public PremiumDropService.View settings(@RequestBody PremiumDropService.SettingsRequest body) {
        return service.settings(body);
    }

    /** Stop strategy: stops before a trade, or cancels the stop-loss and buys back now. */
    @PostMapping("/stop")
    public PremiumDropService.View stop() {
        return service.stop();
    }
}
