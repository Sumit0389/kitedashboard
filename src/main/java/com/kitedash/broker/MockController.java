package com.kitedash.broker;

import com.kitedash.common.Errors;
import com.kitedash.position.PositionService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** The Mock Trading tab: order book, positions, manual square-off and reset. */
@RestController
@RequestMapping("/api/mock")
public class MockController {
    public record ExitRequest(String key) {}

    public record OrdersView(List<MockLedger.Order> orders, long version) {}

    private final MockBroker mock;

    public MockController(MockBroker mock) {
        this.mock = mock;
    }

    @GetMapping("/orders")
    public OrdersView orders() {
        return new OrdersView(mock.orders(), mock.summary().version());
    }

    @GetMapping("/positions")
    public PositionService.Live positions() {
        return mock.live();
    }

    /** Squares off one mock position (key = "SYMBOL|PRODUCT"), or every open mock position when key is missing. */
    @PostMapping("/exit")
    public Map<String, Object> exit(@RequestBody(required = false) ExitRequest body) {
        String key = body == null ? null : body.key();
        List<PositionService.Pos> open = mock.fetchOpenFresh().stream()
                .filter(p -> key == null || key.isBlank() || p.key().equals(key)).toList();
        if (open.isEmpty()) throw new Errors.BadRequest(key == null ? "No open mock positions." : "That mock position is not open.");
        // shorts first, as the real exit does
        List<OrderSpec> specs = new java.util.ArrayList<>();
        for (PositionService.Pos p : open) if (p.qty() < 0) specs.add(new OrderSpec(p.token(), p.exchange(), p.symbol(), p.product(), "BUY", -p.qty()));
        for (PositionService.Pos p : open) if (p.qty() > 0) specs.add(new OrderSpec(p.token(), p.exchange(), p.symbol(), p.product(), "SELL", p.qty()));
        return Map.of("legs", mock.execute(specs, "Manual square-off"));
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        mock.reset();
        return Map.of("ok", true);
    }
}
