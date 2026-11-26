package com.kitedash.risk;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/risk")
public class RiskController {
    public record UpdateRequest(Double maxLoss, Boolean armed, Boolean dryRun, Boolean includeCharges) {}

    private final RiskEngine risk;

    public RiskController(RiskEngine risk) {
        this.risk = risk;
    }

    @GetMapping
    public RiskEngine.View get() {
        return risk.view();
    }

    @PutMapping
    public RiskEngine.View update(@RequestBody UpdateRequest body) {
        return risk.configure(body.maxLoss(), body.armed(), body.dryRun(), body.includeCharges());
    }

    @PostMapping("/exit-all")
    public RiskEngine.View exitAll() {
        return risk.exitAllNow();
    }
}
