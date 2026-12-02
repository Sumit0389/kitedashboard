package com.kitedash.premium;

import com.kitedash.market.Index;

import java.time.LocalTime;
import java.util.List;

/**
 * Rules of the Premium Drop strategy, kept free of I/O so they can be tested.
 *
 * At the start time one call and one put of the nearest expiry are picked whose premium is in the instrument's range,
 * the one closest to the middle of the range, and their prices are marked. The first of the two that falls
 * {@link #ENTRY_DROP} below its mark is sold at market, and a stop-loss buy is placed at the mark. Only one side
 * trades per day. Watching ends at {@link #WATCH_UNTIL}; anything still open is bought back at {@link #SQUARE_OFF}.
 */
public final class PremiumDrop {
    private PremiumDrop() {}

    public static final double ENTRY_DROP = 0.10;
    /** The stop-loss limit is this much above the trigger, so it still fills when the price jumps. */
    public static final double STOP_BUFFER = 0.05;
    public static final LocalTime EARLIEST_START = LocalTime.of(9, 15);
    public static final LocalTime WATCH_UNTIL = LocalTime.of(14, 30);
    public static final LocalTime SQUARE_OFF = LocalTime.of(15, 14);
    public static final LocalTime DEFAULT_START = LocalTime.of(9, 30);
    public static final int MAX_LOTS = 50;
    /** Strikes on each side of the at-the-money strike that are priced when marking. */
    public static final int STRIKES_EACH_SIDE = 30;

    /** The premium range for one instrument, in rupees per unit. */
    public record Range(double min, double max) {
        public double mid() {
            return (min + max) / 2.0;
        }

        public boolean contains(double p) {
            return p >= min && p <= max;
        }
    }

    public static Range range(Index index) {
        return switch (index) {
            case NIFTY -> new Range(200, 220);
            case SENSEX -> new Range(300, 350);
            default -> throw new IllegalArgumentException("Premium Drop runs on NIFTY or SENSEX only");
        };
    }

    /** One priced option considered when marking. */
    public record Priced(double strike, long token, String symbol, int lotSize, double ltp) {}

    /** The option whose price is in range and closest to the middle of it; ties go to the cheaper one. Null when none is in range. */
    public static Priced pick(List<Priced> options, Range range) {
        Priced best = null;
        double bestGap = Double.MAX_VALUE;
        for (Priced p : options) {
            if (!Double.isFinite(p.ltp()) || !range.contains(p.ltp())) continue;
            double gap = Math.abs(p.ltp() - range.mid());
            if (best == null || gap < bestGap - 1e-9 || (Math.abs(gap - bestGap) <= 1e-9 && p.ltp() < best.ltp())) {
                best = p;
                bestGap = gap;
            }
        }
        return best;
    }

    /** The price at or below which the option is sold: 10% under the mark, rounded to the 0.05 tick. */
    public static double entryLevel(double marked) {
        return tick(marked * (1 - ENTRY_DROP));
    }

    /** True once the live price has fallen to the entry level. */
    public static boolean dropped(double ltp, double level) {
        return Double.isFinite(ltp) && ltp > 0 && ltp <= level + 1e-9;
    }

    /** Stop-loss trigger: the marked price, on the 0.05 tick. */
    public static double stopTrigger(double marked) {
        return tick(marked);
    }

    /** Stop-loss limit price: a little above the trigger, rounded up to the 0.05 tick. */
    public static double stopLimit(double trigger) {
        return Math.ceil(trigger * (1 + STOP_BUFFER) * 20 - 1e-9) / 20.0;
    }

    /** True once the live price has risen to the stop trigger. */
    public static boolean stopHit(double ltp, double trigger) {
        return Double.isFinite(ltp) && ltp > 0 && ltp >= trigger - 1e-9;
    }

    /** Rounds to the nearest 0.05, the tick size of index options. */
    public static double tick(double price) {
        return Math.round(price * 20) / 20.0;
    }

    public static void validateStart(LocalTime t) {
        if (t.isBefore(EARLIEST_START) || !t.isBefore(WATCH_UNTIL)) {
            throw new IllegalArgumentException("Start time must be between 09:15 and 14:29.");
        }
    }
}
