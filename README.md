# Kite Dash

A local dashboard for Zerodha Kite Connect.

- **Max-loss guard.** Enter a loss limit. When total P&L reaches it, pending orders are cancelled and every open position is closed.
- **Live option chain.** NIFTY and SENSEX, 5 strikes above and 5 below the current price, re-centring as the market moves.
- **One-click orders.** Every strike has **B** (buy) and **S** (sell) buttons for its call and its put. Pick the lots at the top (default 1); the order is always MARKET, product from `app.strategy.product`, and it is sent the moment you press, with no confirmation. In dry run it is only logged.
- **Open orders tab.** Every unfinished order from Kite (placed here, in the Kite app or on the web), refreshed every few seconds. Tick orders and **Cancel selected**, or **Cancel all open**. In dry run, cancels are only logged.
- **Live positions.** Per-position LTP and P&L over a WebSocket, plus total P&L.
- **One sign-in a day.** "Sign in with Zerodha" replaces pasting a request token.
- **Charges and net P&L.** Brokerage, STT, exchange charges, GST, SEBI charges and stamp duty are calculated from your executed orders, for NSE (NIFTY, BANKNIFTY) and BSE (SENSEX) futures and options. The dashboard shows open-position P&L, booked P&L, charges so far, net after charges, and net if everything were closed now.
- **Two limits, each with a stop-loss and a profit target.** One for all positions, and one for only the positions you tick. Each closes just what it covers, at the max loss or at the profit target, whichever comes first.
- **Deploy Strategy.** Ratio spreads on NIFTY and SENSEX: search strikes by premium range from live quotes, deploy at market in one click. **Premium Drop**: a once-a-day automatic option sell with a stop-loss, asked about at sign-in.
- **Dry run.** While it is on, every order (exits and strategy deploys) is only written to the log. Nothing is sent to Zerodha.
- **Analysis tab (on demand).** Open-interest charts for NIFTY, BANKNIFTY and SENSEX. Nothing runs until you press a button.
- **Mock Trading button.** Opens the separate Kite Dash Mock Trading app (`../kitedash-mock`, port 8081) in a new tab. Paper trading lives there, with its own account, data and limits, and cannot touch this app or your real account.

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
   After pulling a change that removes classes (like the move of mock trading to its own app), run `.\mvnw.cmd clean spring-boot:run` once so old compiled classes are not picked up.
4. Open **http://127.0.0.1:8080** and sign in with Zerodha.

## Every morning

Open the page and click **Sign in with Zerodha**. If your session is still valid you go straight to the dashboard. If the redirect does not work, use "Paste a request token instead" and paste either the token or the whole redirect URL.

## Using the loss guard

1. Type a **Max loss** (for example 5000), a **Book profit at** target (for example 10000), or both, and click **Arm**. Leave a box empty to not use that side.
2. The big number is today's total P&L (closed plus open positions). The runway bar shows where it sits between break-even and the exit line.
3. At `P&L <= -Max loss`, or at `P&L >= +Book profit`, the app cancels pending orders, buys back short legs first (frees margin), then sells long legs, and shows a report of every order. Whichever is reached first fires; the other is then off.
4. The state then stays at **Limit reached** (or **Target reached**) until you press **Re-arm**. It never fires twice.
5. The exit uses MARKET orders, so the profit actually booked can be a little below the target. The target is where closing starts, not a guaranteed amount.

### Selected positions limit
A second, independent limit covers only the positions you tick in the Positions tab.
1. Tick the positions (the header box ticks every open one).
2. Enter **Max loss, selected**, **Book profit at**, or both (for example 500 and 1000), and click **Arm**. The row shows the combined P&L of the ticked positions and the room left to each side.
3. When that combined P&L reaches `-Max loss` or `+Book profit`, whichever comes first, only the ticked positions are closed (and only their pending orders cancelled). Everything else stays open.
4. Ticks are locked while this limit is armed. **Exit selected** closes them by hand at any time.

Both limits can be armed together. Exits never overlap: if both fire, the second one waits and then closes whatever is still open.

**The app starts in dry-run mode every time.** In dry run the limits still watch your real positions, but every order they would send is only written to the log and shown in the report as `dry run`. Test the whole flow that way first, then untick **Dry run** (you are asked to confirm). Dry run is deliberately not remembered across restarts. For paper trading with fills, use the separate Mock Trading app.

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
| `app.capture.indices` | `NIFTY,BANKNIFTY,SENSEX` | Indices whose open interest is captured |
| `app.mock-app-url` | `http://127.0.0.1:8081` | The Mock Trading app: header button, and where its Zerodha sign-ins are handed on |
| `app.capture.interval-minutes` | `5` | Snapshot interval |
| `app.capture.range-percent` | `10` | Strikes within this % of spot are stored |
| `app.strategy.default-lots` | `2` | Lots pre-filled in Deploy Strategy |
| `app.strategy.product` | `NRML` | Default product for strategy orders |
| `app.strategy.tag` | `KDASHSTRAT` | Tag on every strategy order |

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
- NIFTY, BANKNIFTY and SENSEX are captured. Remove one from `app.capture.indices` to stop capturing it.

## Deploy Strategy tab

### Ratio Spread
- **Rule, always:** buy the strike nearer the index, sell more of the strike farther away, on the out-of-the-money side (call side: sell strike above the buy strike; put side: sell strike below). The server refuses any pair that breaks it.
- Choose the index (NIFTY 50 or SENSEX), expiry, **credit or debit**, **call or put side**, ratio (1:2, 1:3 or 2:3), the premium range in index points per set (for example credit 5 to 15), how many strikes up and down from ATM to consider, lots (default 2) and product (NRML or MIS).
- **Find strikes** fetches live quotes for that window in one call and lists every buy/sell pair whose net premium is inside the range, closest to the middle of the range first. Each row shows both legs with LTP and the best ask/bid, net per set and in rupees, max profit (at the sell strike at expiry), breakevens, and where the unlimited-risk side starts.
- **Deploy** sends both legs at MARKET, buy leg first, then the sell leg. In dry run both orders are only logged; with live orders on you are asked to confirm, and the sell leg is not sent if the buy leg fails. If dry run was switched after you searched, deploy is refused until you search again.
- The extra sold options are naked. Protect the trade with the selected-positions limit.

### Premium Drop
A once-a-day option-selling strategy, on **one** instrument per day: NIFTY 50 or SENSEX.

1. **At sign-in** the app asks *Run Premium Drop today?* with the instrument, start time (default 09:30) and lots (default 1). **Yes** schedules it for today; **No** means nothing runs today. You can also turn **Run today** on or off later in the tab. The answer and today's run are saved, so a restart continues where it left off.
2. **At the start time** it prices the nearest expiry and marks one call and one put: NIFTY with a premium of 200 to 220 (the one closest to 210), SENSEX 300 to 350 (closest to 325). If the app was not ready at the start time, it marks as soon as it is (before 14:30) and says so in the event log.
3. **Until 14:30** it watches both on live ticks. The first one to fall **10% below its mark** (210 to 189) is **sold at market**, product NRML. The other side is no longer watched: **one trade a day**, never both sides.
4. **Stop-loss** right after the sell: a buy at the marked price, as an SL-limit order (trigger at the mark, limit 5% above it, because exchanges do not accept SL-M on index options).
5. **15:14 square-off**: anything still open is bought back at market (the stop-loss order is cancelled first). A stop-loss hit ends the day; there is no re-entry. If neither side falls 10% by 14:30, there is no trade.
6. **Stop strategy** stops it at any time; with a position open it cancels the stop-loss and buys back at market now.

The tab shows the state, a countdown to the next step, both marked options with their entry level, live price and how far they have fallen, the trade with its stop-loss and P&L, and a time-stamped event log.

In this app:
- **Dry run** (the header checkbox) is checked when the sell happens: in dry run the sell, the stop-loss and the buy-back are only logged, and the app watches the stop itself on live prices. The run keeps the mode it entered with for the rest of the day.
- **Live**: the sell is confirmed from Kite's order history before the stop-loss order goes in. If Zerodha refuses the stop-loss order, the app keeps the stop itself and buys back at market when the price reaches the mark (keep the app running). If the stop-loss order is cancelled outside the strategy, the app takes over the stop the same way.
- If the position is closed some other way (a loss limit, a manual exit), the strategy notices, cancels its stop-loss order and ends the day. The square-off never buys more than is actually held short.
- Your overall and selected-positions limits cover this position like any other.

## Dry run and the Mock Trading app

- **Dry run (the header checkbox) is on at every start.** While it is on, nothing is sent to Zerodha: strategy deploys, loss-limit exits and manual exits are written to the log (`DRY RUN ... would send MARKET ...`) and listed in the report. No pending orders are cancelled.
- The P&L card, the Positions tab and both limits always show and watch your **real** Kite positions, in dry run too. The ticked positions are the same in both modes.
- Paper trading moved to its own app, **Kite Dash Mock Trading**, in `../kitedash-mock`. It runs on port 8081 with its own data folder, its own loss limits and ticks, and no code that can place a real order. The **Mock Trading** button in the header opens it. See its README.
- Mock orders from before the split are still in the `mock_order` table of `data/kitedash.db`; this app no longer reads them.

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
store/     SQLite access (open-interest snapshots)
broker/    order routing (dry-run log or Zerodha), quotes, live order placement
deploy/    Deploy Strategy tab: ratio spread search and deploy
premium/   Premium Drop strategy: rules, the daily run, Zerodha orders and endpoints
orders/    option-chain BUY / SELL buttons, open orders and cancelling
capture/   quiet background open-interest capture
oi/        open-interest analysis (pure maths, service, endpoints)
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
| `GET /api/auth/callback` | Redirect target registered in the Kite console. With `app=mock` it forwards the token to the Mock Trading app |
| `POST /api/auth/session` | Fallback: `{ "requestToken": "..." }` (token or full URL) |
| `GET /api/auth/status`, `POST /api/auth/logout` | Session state, sign out |
| `GET /api/stream` | Server-Sent Events: combined snapshot (`event: snapshot`) |
| `GET /api/risk`, `PUT /api/risk` | Read or set `{ maxLoss, target, armed, dryRun, includeCharges, selMaxLoss, selTarget, selArmed, selection }` (0 clears a max loss or target) |
| `POST /api/risk/exit-selected` | Manual exit of the ticked positions |
| `GET /api/strategy/options` | Indices, expiries, lot sizes, ratios and defaults |
| `POST /api/strategy/ratio-spread/search` | Candidate pairs `{ index, expiry, side, type, ratio, minPremium, maxPremium, strikes, lots }` |
| `POST /api/strategy/ratio-spread/deploy` | Send one pair at market `{ index, expiry, side, ratio, lots, buySymbol, sellSymbol, product, dryRun }` |
| `GET /api/strategy/premium-drop` | Premium Drop settings, today's run, marked options, trade and event log |
| `POST /api/strategy/premium-drop/today` | Run today or not `{ run, index, startTime, lots }` (the sign-in prompt and the Run today switch) |
| `PUT /api/strategy/premium-drop/settings` | Save `{ index, startTime, lots }` without answering for today |
| `POST /api/strategy/premium-drop/stop` | Stop strategy: stop watching, or cancel the stop-loss and buy back now |
| `GET /api/app` | Where the Mock Trading app lives, product and max lots for the chain buttons |
| `POST /api/orders/quick` | Chain button: `{ index, expiry, strike, kind: CE\|PE, side: BUY\|SELL, lots, dryRun }`, one MARKET order |
| `GET /api/orders/open?fresh=` | Unfinished orders from Kite |
| `POST /api/orders/cancel`, `POST /api/orders/cancel-all` | Cancel `{ orderIds: [...] }`, or every cancellable open order |
| `POST /api/risk/exit-all` | Manual exit |
| `GET /api/option-chain/{NIFTY\|SENSEX}`, `PUT .../expiry` | Chain view, choose expiry |
| `GET /api/positions` | Positions with live P&L, split into booked and open |
| `GET /api/charges` | Charges so far, estimated closing charges, per-order list |
| `GET /api/analysis/oi/options` | Captured indices, expiries and snapshot counts |
| `GET /api/analysis/oi?index=&expiry=&base=` | Fresh snapshot, then the open-interest analysis |
