package com.kitedash.deploy;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/strategy")
public class DeployController {
    private final DeployService deploy;

    public DeployController(DeployService deploy) {
        this.deploy = deploy;
    }

    @GetMapping("/options")
    public DeployService.Options options() {
        return deploy.options();
    }

    /** POST because it takes a body; it reads quotes and changes nothing. */
    @PostMapping("/ratio-spread/search")
    public DeployService.SearchResult search(@RequestBody DeployService.SearchRequest body) {
        return deploy.search(body);
    }

    @PostMapping("/ratio-spread/deploy")
    public DeployService.DeployResult deploy(@RequestBody DeployService.DeployRequest body) {
        return deploy.deploy(body);
    }
}
