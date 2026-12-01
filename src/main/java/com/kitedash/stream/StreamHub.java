package com.kitedash.stream;

import com.kitedash.auth.AuthService;
import com.kitedash.auth.KiteSession;
import com.kitedash.charges.ChargeService;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.market.OptionChainService;
import com.kitedash.orders.OpenOrderService;
import com.kitedash.position.PositionService;
import com.kitedash.risk.RiskEngine;
import com.kitedash.ticker.TickerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pushes one combined snapshot to every open dashboard a couple of times a second over Server-Sent Events.
 * One snapshot carries everything the page shows, so the browser never polls and never has to stitch responses together.
 * Nothing is built while no browser is connected.
 */
@Component
public class StreamHub {
    private static final Logger log = LoggerFactory.getLogger(StreamHub.class);

    public record TickerInfo(boolean connected, long lastTickAgeMs) {}

    public record Snapshot(long now, AuthService.Status session, boolean instrumentsReady, String instrumentsError,
                           TickerInfo ticker, RiskEngine.View risk, PositionService.Live positions,
                           ChargeService.Summary charges, int openOrders, Map<String, OptionChainService.ChainView> chains) {}

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    private final AuthService auth;
    private final KiteSession session;
    private final TickerService ticker;
    private final RiskEngine risk;
    private final PositionService positions;
    private final OptionChainService chains;
    private final InstrumentService instruments;
    private final ChargeService charges;
    private final OpenOrderService openOrders;

    public StreamHub(AuthService auth, KiteSession session, TickerService ticker, RiskEngine risk,
                     PositionService positions, OptionChainService chains, InstrumentService instruments, ChargeService charges,
                     OpenOrderService openOrders) {
        this.auth = auth;
        this.session = session;
        this.ticker = ticker;
        this.risk = risk;
        this.positions = positions;
        this.chains = chains;
        this.instruments = instruments;
        this.charges = charges;
        this.openOrders = openOrders;
    }

    public SseEmitter register() {
        SseEmitter emitter = new SseEmitter(0L); // 0 = never time out
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        send(emitter, build()); // first paint without waiting for the next tick of the loop
        return emitter;
    }

    @Scheduled(fixedDelayString = "${app.push.interval-ms}")
    void push() {
        if (emitters.isEmpty()) return;
        chains.refresh();
        Snapshot snapshot = build();
        for (SseEmitter emitter : emitters) send(emitter, snapshot);
    }

    private void send(SseEmitter emitter, Snapshot snapshot) {
        try {
            emitter.send(SseEmitter.event().name("snapshot").data(snapshot, MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            emitters.remove(emitter);
            log.debug("Dropped a dashboard connection: {}", e.getMessage());
        }
    }

    private Snapshot build() {
        boolean active = session.isActive();
        Map<String, OptionChainService.ChainView> views = new LinkedHashMap<>();
        if (active) {
            for (Index index : Index.CHAIN) views.put(index.name(), chains.view(index));
        }
        return new Snapshot(
                System.currentTimeMillis(),
                auth.status(),
                instruments.ready(),
                instruments.error(),
                new TickerInfo(ticker.isConnected(), ticker.lastTickAgeMs()),
                risk.view(),
                active ? positions.live() : positions.emptyView(),
                charges.summary(),
                active ? openOrders.count() : 0,
                views);
    }
}
