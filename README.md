# Kite Dash

A local dashboard for Zerodha Kite Connect.

- **Max-loss guard.** Enter a loss limit. When total P&L reaches it, pending orders are cancelled and every open position is closed.
- **Live option chain.** NIFTY and SENSEX, 5 strikes above and 5 below the current price, re-centring as the market moves.
- **Live positions.** Per-position LTP and P&L over a WebSocket, plus total P&L.
- **One sign-in a day.** "Sign in with Zerodha" replaces pasting a request token.
- **Charges and net P&L.** Brokerage, STT, exchange charges, GST, SEBI charges and stamp duty are calculated from your executed orders, for NSE (NIFTY, BANKNIFTY) and BSE (SENSEX) futures and options. The dashboard shows open-position P&L, booked P&L, charges so far, net after charges, and net if everything were closed now.
- **Analysis tab (on demand).** Open-interest charts for NIFTY and BANKNIFTY, and a strategy and market-regime analysis for NIFTY and SENSEX. Nothing runs until you press a button.

Stack: Spring Boot 4 (Java 21, virtual threads), the official `kiteconnect` 3.5.1 SDK, SQLite for captured data, and a build-free frontend (plain HTML, CSS and ES modules served by Spring Boot).

## First-time setup

1. **Register the redirect URL** in the [Kite developer console](https://developers.kite.trade) for your app:
   `http://127.0.0.1:8080/api/auth/callback`
2. **Set your keys** as environment variables (PowerShell):
   ```powershell
   $env:KITE_API_KEY    = "your_api_key"
   $env:KITE_API_SECRET = "your_api_secret"
   ```
   Or put them in `config/application.yml` next to the jar (git-ignored):
   ```yaml
   app:
     kite:
       api-key: your_api_key
       api-secret: your_api_secret
   ```
3. **Run** (needs JDK 21):
   ```powershell
   .\mvnw.cmd spring-boot:run
   ```
4. Open **http://127.0.0.1:8080** and sign in with Zerodha.

## Every morning

Open the page and click **Sign in with Zerodha**. If your session is still valid you go straight to the dashboard. If the redirect does not work, use "Paste a request token instead" and paste either the token or the whole redirect URL.

## Using the loss guard

1. Type a **Max loss** (for example 5000) and click **Arm**.
2. The big number is today's total P&L (closed plus open positions). The runway bar shows where it sits between break-even and the exit line.
3. At `P&L <= -Max loss` the app cancels pending orders, buys back short legs first (frees margin), then sells long legs, and shows a report of every order.
4. The state then stays at **Limit reached** until you press **Re-arm**. It never fires twice.

**The app starts in dry-run mode every time.** Dry run logs what it would send and places nothing. Test the whole flow that way first, then untick **Dry run** (you are asked to confirm). Dry run is deliberately not remembered across restarts.

If you arm while P&L is already past the limit, positions are closed immediately. The UI asks you to confirm that.

## How it stays fast

| Path | Design |
|---|---|
| Ticks to risk check | One WebSocket, in-memory quote cache, the check is a loop over a handful of positions with no allocation and no network |
| Safety net | Positions are re-read from REST every 3 s and the check also runs once a second, so a silent WebSocket cannot blind it. Ticks older than 4 s fall back to Kite's own last price |
| Exit | Orders for each side go out in parallel on virtual threads, paced to stay under Kite's rate limit. The exit can start only once (compare-and-set) |
| Browser | One Server-Sent Events stream, one combined snapshot twice a second, table cells updated in place |
| Option chain | The instruments dump is loaded once per login; only the 22 strikes in the window are subscribed (full mode, for open interest) and the window follows the spot |

## Configuration (`src/main/resources/application.yml`)

| Setting | Default | Meaning |
|---|---|---|
| `app.risk.dry-run` | `true` | Start in dry-run mode |
| `app.risk.market-hours-only` | `true` | Only evaluate 09:15 to 15:30 IST on weekdays (turn off to test after hours) |
| `app.risk.market-protection` | `-1` | Sent with MARKET exit orders; `-1` lets Kite apply automatic protection |
| `app.risk.auto-slice` | `true` | Let Kite split quantities above the exchange freeze limit |
| `app.risk.max-exit-retries` | `2` | Extra passes if something is still open |
| `app.market.strikes-each-side` | `5` | Strikes above and below ATM |
| `app.push.interval-ms` | `500` | Dashboard refresh rate |
| `app.charges.enabled` | `true` | Track charges from executed orders |
| `app.charges.*` | Zerodha's current rates | Brokerage, STT, exchange, GST, SEBI and stamp rates (NSE and BSE) |
| `app.capture.indices` | `NIFTY,BANKNIFTY` | Indices whose open interest is captured |
| `app.capture.interval-minutes` | `5` | Snapshot interval |
| `app.capture.range-percent` | `10` | Strikes within this % of spot are stored |
| `app.analysis.strategy-indices` | `NIFTY,SENSEX` | Indices tested in the strategy analysis |
| `app.analysis.cost-bps` | `2` | Assumed cost per side in the backtests |

## Charges

The Charges tab is Zerodha's brokerage calculator, but fed by your real orders instead of typed-in numbers.

- **Charges so far:** every executed NFO and BFO futures or options order today, priced with Zerodha's formulas: brokerage per executed order (options flat Rs 20, futures the lower of Rs 20 and 0.03%), STT on the sell side, stamp duty on the buy side, exchange charges and SEBI charges on turnover, and 18% GST on brokerage plus exchange and SEBI charges.
- **To close open positions:** an estimate of what the closing orders would cost at the latest prices. Closing a long pays STT, closing a short pays stamp duty.
- **Net after charges** is total P&L minus charges so far. **Net if closed now** also subtracts the closing cost.
- **Count charges toward the limit** (checkbox on the risk card, off by default): when on, the max-loss guard compares net P&L, after charges paid and the cost of closing, with your limit, and the gauge follows. If arming or switching this on would already breach the limit, you are asked to confirm first.
- The formulas reproduce Zerodha's calculator to the paisa for NSE and BSE, futures and options. The tests use the figures from their calculator. Rates live in `application.yml` under `app.charges` and need updating if Zerodha or the exchanges change them.
- Only today's orders are counted. A position carried over from an earlier day paid its opening charges then. Equity and other segments are skipped. STT and stamp duty are rounded to a whole rupee as in the calculator, so actual contract-note values can differ by a few rupees.

## Analysis tab

Everything here is on demand. The only background work is the small open-interest capture described below.

### Open interest
- **Capture (quiet, automatic).** While the app is running, you are signed in and the market is open, one snapshot of each configured index is stored every 5 minutes (plus one at 15:29 for the close). It costs one LTP call and a few quote calls per index, with no WebSocket and no computation. Data goes to `data/kitedash.db` and is kept for 400 days. Turn it off with `app.capture.enabled: false`.
- **Analyze open interest.** Pick the index, expiry and what to compare with (market open, 30 minutes ago, 1 hour ago, previous close). The app takes one fresh snapshot, then shows total call and put OI, the put/call ratio (overall and near the money), the floor (most put OI), ceiling (most call OI) and max pain, three charts (OI by strike, change in OI by strike, totals through the day), and a plain-language read that classifies each big move as writing, buying, short covering or unwinding.
- Only the days the app was running are captured. The first day has no "previous close", and the timeline needs at least three snapshots.
- Add `SENSEX` to `app.capture.indices` to capture it too.

### Strategies
- Press **Analyze market** (daily or hourly candles). The first run downloads history from Kite's historical API (about 8 years of daily candles, 2 of hourly) and caches it, so later runs only fetch the newest days. This needs historical-data access on your Kite Connect plan.
- About 220 strategies are tested on each index: SMA and EMA crossovers, price versus average, breakouts, and RSI reversals, each long-only and long-and-short. Signals are decided at the close and traded at the **next open**, with a cost of 2 bps per side.
- **Ranking is for robustness, not hindsight.** The score is the median Sharpe across rolling 12-month windows, blended with the average of neighbouring settings (so 20/50 only ranks high if 21/50 and 20/55 also work). The return, drawdown and win-rate columns are in-sample and optimistic.
- **Walk-forward test:** settings are chosen on three years of data, then traded on the next six months, rolling forward. This is the honest estimate, shown against buy and hold.
- **Current market read:** trend (up, down, range), trend strength (ADX), volatility percentile, momentum, nearby levels and a two-ATR reference level, plus which strategy did best on past days that looked like today. If open-interest snapshots exist for the index, the read says whether they agree with the price trend.
- Nifty and Sensex move almost together, so small differences between their best averages are mostly noise.
- This describes past behaviour and today's conditions. It is not a recommendation, and index backtests do not include option decay, implied volatility or slippage.

## Safety notes

- The server binds to `127.0.0.1` only and refuses foreign hosts, cross-site requests and state-changing calls without the `X-Requested-With` header. There are no user accounts. Do **not** expose it to a network without adding real authentication.
- This is a safety net, not a guarantee. Gaps, slippage, a crash, or lost internet can make a loss larger than the limit.
- It cannot stop you placing new orders from the Kite app. It only closes positions after the limit is hit.
- **P&L basis:** total P&L uses Kite's formula on *net* positions (`sell value - buy value + net qty x LTP`), the same figure as the Kite positions page. For positions carried over from a previous day this is P&L since entry, not just today's move. If you want a day-only limit, change `PnlMath` / `PositionService`.
- Run a tiny live test (one lot) before relying on it.

## Project layout

```
auth/      Kite login, session holder, the single gateway for Kite REST calls
ticker/    KiteTicker wrapper, subscription manager, tick cache
market/    instruments cache, option-chain window, endpoints
charges/   Zerodha charge formulas, order-history pricing, endpoint
store/     SQLite access (open-interest snapshots, cached candles)
capture/   quiet background open-interest capture
oi/        open-interest analysis (pure maths, service, endpoints)
strategy/  indicators, strategy grid, backtester, regime, walk-forward, candle download, job runner
position/  position snapshot, live P&L, endpoints
risk/      risk engine (state machine), exit executor, settings store
stream/    Server-Sent Events hub
web/       request guard filter, error handler
static/    index.html (sign in), dashboard.html, css, js
```

## API

| Method and path | Purpose |
|---|---|
| `GET /api/auth/login` | Redirects to Zerodha's login |
| `GET /api/auth/callback` | Redirect target registered in the Kite console |
| `POST /api/auth/session` | Fallback: `{ "requestToken": "..." }` (token or full URL) |
| `GET /api/auth/status`, `POST /api/auth/logout` | Session state, sign out |
| `GET /api/stream` | Server-Sent Events: combined snapshot (`event: snapshot`) |
| `GET /api/risk`, `PUT /api/risk` | Read or set `{ maxLoss, armed, dryRun, includeCharges }` |
| `POST /api/risk/exit-all` | Manual exit |
| `GET /api/option-chain/{NIFTY\|SENSEX}`, `PUT .../expiry` | Chain view, choose expiry |
| `GET /api/positions` | Positions with live P&L, split into booked and open |
| `GET /api/charges` | Charges so far, estimated closing charges, per-order list |
| `GET /api/analysis/oi/options` | Captured indices, expiries and snapshot counts |
| `GET /api/analysis/oi?index=&expiry=&base=` | Fresh snapshot, then the open-interest analysis |
| `POST /api/analysis/strategies` | Start one strategy analysis `{ "timeframe": "DAY" or "HOUR" }` |
| `GET /api/analysis/strategies?timeframe=` | Progress and the newest report |
