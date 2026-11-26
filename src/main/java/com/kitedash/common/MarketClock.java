package com.kitedash.common;

import com.kitedash.config.AppProperties;
import org.springframework.stereotype.Component;

import java.time.*;

@Component
public class MarketClock {
    private final Clock clock;
    private final LocalTime open;
    private final LocalTime close;

    public MarketClock(Clock clock, AppProperties props) {
        this.clock = clock;
        this.open = LocalTime.parse(props.market().open());
        this.close = LocalTime.parse(props.market().close());
    }

    public boolean isOpen() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        DayOfWeek day = now.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) return false;
        LocalTime t = now.toLocalTime();
        return !t.isBefore(open) && t.isBefore(close);
    }

    public ZonedDateTime now() {
        return ZonedDateTime.now(clock);
    }

    public LocalDate today() {
        return LocalDate.now(clock);
    }
}
