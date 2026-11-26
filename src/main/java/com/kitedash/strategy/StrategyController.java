package com.kitedash.strategy;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/analysis/strategies")
public class StrategyController {
    public record RunRequest(String timeframe) {}

    private final StrategyService service;

    public StrategyController(StrategyService service) {
        this.service = service;
    }

    /** Starts one analysis run. Nothing happens in the background unless this is called. */
    @PostMapping
    public StrategyService.State run(@RequestBody RunRequest body) {
        return service.start(body.timeframe());
    }

    /** Progress of the current run plus the newest finished report for the requested timeframe. */
    @GetMapping
    public StrategyService.State get(@RequestParam(name = "timeframe", required = false, defaultValue = "DAY") String timeframe) {
        return service.get(timeframe);
    }
}
