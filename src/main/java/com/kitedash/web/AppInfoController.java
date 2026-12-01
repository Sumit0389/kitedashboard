package com.kitedash.web;

import com.kitedash.config.AppProperties;
import com.kitedash.orders.QuickOrderService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tells the page where the separate Mock Trading app lives, and the defaults for the option-chain order buttons. */
@RestController
public class AppInfoController {
    public record Info(String app, String mockAppUrl, String product, int maxLots) {}

    private final AppProperties props;

    public AppInfoController(AppProperties props) {
        this.props = props;
    }

    @GetMapping("/api/app")
    public Info info() {
        return new Info("main", props.mockAppBase(), props.strategy().product(), QuickOrderService.MAX_LOTS);
    }
}
