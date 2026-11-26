package com.kitedash.market;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/option-chain")
public class OptionChainController {
    public record ExpiryRequest(String expiry) {}

    private final OptionChainService chains;

    public OptionChainController(OptionChainService chains) {
        this.chains = chains;
    }

    @GetMapping("/{index}")
    public OptionChainService.ChainView get(@PathVariable("index") String index) {
        return chains.view(Index.parse(index));
    }

    @PutMapping("/{index}/expiry")
    public OptionChainService.ChainView setExpiry(@PathVariable("index") String index, @RequestBody ExpiryRequest body) {
        Index ix = Index.parse(index);
        chains.selectExpiry(ix, body.expiry());
        return chains.view(ix);
    }
}
