package com.kitedash.oi;

import com.kitedash.market.Index;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/analysis/oi")
public class OiController {
    private final OiAnalysisService service;

    public OiController(OiAnalysisService service) {
        this.service = service;
    }

    @GetMapping("/options")
    public OiAnalysisService.Options options() {
        return service.options();
    }

    /** Runs only when called: takes a fresh snapshot, then analyses stored data. */
    @GetMapping
    public OiAnalysisService.Result analyze(@RequestParam(name = "index") String index,
                                            @RequestParam(name = "expiry", required = false) String expiry,
                                            @RequestParam(name = "base", required = false, defaultValue = "OPEN") String base) {
        return service.analyze(Index.parse(index), expiry, OiAnalysisService.Base.parse(base));
    }
}
