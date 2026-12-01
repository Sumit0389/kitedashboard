package com.kitedash.orders;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    public record CancelRequest(List<String> orderIds) {}

    private final QuickOrderService quick;
    private final OpenOrderService openOrders;

    public OrderController(QuickOrderService quick, OpenOrderService openOrders) {
        this.quick = quick;
        this.openOrders = openOrders;
    }

    /** The BUY / SELL buttons in the option chain: one MARKET order, sent at once (or logged, in dry run). */
    @PostMapping("/quick")
    public QuickOrderService.Result quick(@RequestBody QuickOrderService.Request body) {
        return quick.place(body);
    }

    /** Unfinished orders from Kite, newest first. fresh=true reads Kite now instead of the last poll. */
    @GetMapping("/open")
    public OpenOrderService.View open(@RequestParam(name = "fresh", defaultValue = "false") boolean fresh) {
        return openOrders.view(fresh);
    }

    @PostMapping("/cancel")
    public OpenOrderService.CancelResult cancel(@RequestBody CancelRequest body) {
        return openOrders.cancel(body == null || body.orderIds() == null ? List.of() : body.orderIds());
    }

    @PostMapping("/cancel-all")
    public OpenOrderService.CancelResult cancelAll() {
        return openOrders.cancel(null);
    }
}
