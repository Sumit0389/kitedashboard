package com.kitedash.risk;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/risk")
public class RiskController {
    private final RiskEngine risk;

    public RiskController(RiskEngine risk) {
        this.risk = risk;
    }

    @GetMapping
    public RiskEngine.View get() {
        return risk.view();
    }

    /** Body: any of { maxLoss, target, armed, dryRun, includeCharges, selMaxLoss, selTarget, selArmed, selection: ["SYMBOL|PRODUCT", ...] } */
    @PutMapping
    public RiskEngine.View update(@RequestBody RiskEngine.Update body) {
        return risk.configure(body);
    }

    @PostMapping("/exit-all")
    public RiskEngine.View exitAll() {
        return risk.exitAllNow();
    }

    @PostMapping("/exit-selected")
    public RiskEngine.View exitSelected() {
        return risk.exitSelectedNow();
    }
}
