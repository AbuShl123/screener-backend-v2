# WebSocket Feed API — `/ws`

> **Audience**: frontend engineers/agents building the live screener UI. This is the contract for
> the `/ws` endpoint: how to connect and authenticate, every message the server sends, the exact
> payload shapes, and how the client should react to each.
>
> For getting the token (register/login/refresh), see [`auth-api.md`](./auth-api.md). For the list
> of instruments the screener tracks, see [`ticker-list-api.md`](./ticker-list-api.md).

---

## 1. Overview

One WebSocket connection carries the whole live feed. The server pushes and the client almost
only listens.

- About every **100ms** the server sends what changed in that window.
- Every message is one JSON object in its own text frame, wrapped in a common **envelope**
  (`type`, instrument identity, `data`). `type` says how to read `data`.
- On connect, and whenever a resync is needed, the server sends one **`SNAPSHOT`** holding the
  full current state and the most recent trade and spike alerts. Live messages after it are applied on top.
- Four kinds of data:
  - **`DEPTH`**: classified order-book levels (state: a book is upserted and removed).
  - **`TRADE`**: a large executed trade (an event: it happened once and never changes) (§3.8).
  - **`CLUSTER`**: layered order clusters, one large order split across many consecutive levels
    (state, like depth) (§3.9).
  - **`PRICE_SPIKE`** / **`VOLUME_SPIKE`**: a sudden price move or volume surge (events, like
    trades) (§3.10).
- Bursts (many same-side trades over seconds) will arrive later as a new `type` on the same socket. **Clients must ignore types they don't know** (§4.2).

The depth feed only contains books that **currently have at least one notable level** (tier 1–4).
A tracked instrument with nothing notable near its mid-price isn't in the feed at all, so the feed
is a *subset* of the universe returned by `GET /api/tickers`. A book enters with a `DEPTH` message
carrying levels and leaves with a `DEPTH` message whose `data` is `null`.

Each user's feed is shaped by their own classification rules (configured through the rules API),
or by the global defaults if they have none. The client doesn't see the difference: the message
format is identical. Nothing about rules is sent over the socket. When the user edits a rule, the
open socket receives a fresh `SNAPSHOT` with the new tiers automatically; no reconnect is needed.

---

## 2. Connecting

### 2.1 URL

```
ws(s)://<host>/ws?token=<accessToken>
```

- **Local dev**: `ws://localhost:8080/ws?token=<accessToken>`
- **Production**: `wss://tc-screener.com/ws?token=<accessToken>` (always `wss://` in prod)

There is no `/api` prefix. The path is exactly `/ws`.

### 2.2 Authentication and access

The token goes in the **`token` query parameter**, because the browser `WebSocket` constructor
can't set an `Authorization` header.

- Use the **access token** (the JWT from `/api/auth/login` or `/api/auth/refresh`, the one sent as
  `Authorization: Bearer` on REST calls). **Not** the refresh token.
- On connect the server validates the token, then checks that the user has **screener access**
  (an active trial or subscription; admins always pass). If either check fails, the socket is
  closed immediately with code **1008 (VIOLATED_POLICY)**. The close **reason** tells the cases
  apart:

| Close reason | Cause | Client action |
|---|---|---|
| `"Missing token"` | No `token` query param. | Client bug. Fix the URL. |
| `"Invalid or expired token"` | Bad signature or expired JWT. | Refresh the access token, then reconnect. If the refresh fails → login. |
| `"Subscription required"` | Valid token, but the trial/subscription has expired. | **Don't reconnect.** Show the paywall/plans page. Reconnect only after a successful purchase. |

```js
const ws = new WebSocket(`wss://tc-screener.com/ws?token=${encodeURIComponent(getAccessToken())}`);
```

> **Checks happen only at connect time.** An open socket is not closed when the JWT or the
> subscription expires mid-session. Don't rely on that: every reconnect (network blip, eviction,
> deploy) goes through both checks again. Keep the access token fresh (`auth-api.md` §4.4) so a
> reconnect always has a valid one.

### 2.3 After connecting

Nothing is required from the client. On the next server tick (~100ms) a full `SNAPSHOT` arrives
without being requested. Live messages follow.

---

## 3. Message format — server → client

Every frame is a JSON string; `JSON.parse(event.data)` gives one message object. Every message has
a `type`.

### 3.1 The envelope

Every message except `SNAPSHOT` has exactly these fields, in this order:

```json
{ "type": "DEPTH", "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT", "data": { } }
```

| Field | Meaning |
|---|---|
| `type` | What the message is, and how to read `data`. |
| `exchange`, `market`, `symbol` | The instrument the message is about (§3.6). |
| `data` | The payload. Its shape depends on `type`. |

### 3.2 `SNAPSHOT` — the full current state

```json
{
  "type": "SNAPSHOT",
  "data": [
    { "type": "DEPTH", "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT",
      "data": { "bids": [ /* levels */ ], "asks": [ /* levels */ ] } },
    { "type": "DEPTH", "exchange": "BINANCE", "market": "SPOT", "symbol": "ETHUSDT",
      "data": { "bids": [ /* levels */ ], "asks": [ /* levels */ ] } },
    { "type": "TRADE", "exchange": "BINANCE", "market": "FUTURES", "symbol": "SOLUSDT",
      "data": { "id": "BINANCE_FUTURES:SOLUSDT:3653778376", "side": "SELL", /* … §3.8 */ } }
  ]
}
```

The only message without instrument fields, since it covers many instruments. Sent:

- once, automatically, right after connecting;
- after the client sends `SNAPSHOT_REQUEST` (§5);
- after the user's classification rules change.

Each entry of `data` is **a complete envelope, byte-for-byte what you would receive live** for
that instrument. Run each one through the same per-type handler as live messages (§4).

**How to treat it** depends on the type:

- **Depth**: replace your depth state. Clear all books, then handle each `DEPTH` entry. Any book
  you had that isn't in the snapshot is gone.
- **Trades**: **don't clear**. Trade alerts are history, not state: merge the snapshot's `TRADE`
  entries into your list by `id` and don't notify the user about them (§3.8.5).
- **Clusters**: replace your cluster state, like depth. Clear all clusters, then handle each
  `CLUSTER` entry, and don't raise cluster alerts for them (§3.9.3).

Notes:

- `data` may be an empty array (nothing notable anywhere right now, no recent trade alerts, no
  clusters).
- Entries come in no particular order and mix types. Sort trade alerts by `time` yourself.
- Snapshot entries never have `"data": null`.

### 3.3 `DEPTH` with `data` — an order book was added or changed

```json
{
  "type": "DEPTH",
  "exchange": "BINANCE",
  "market": "FUTURES",
  "symbol": "BTCUSDT",
  "data": {
    "bids": [ [65432.1, 0.85, 2, 1716680000000, 0.0123] ],
    "asks": [ ]
  }
}
```

`data` holds the **current top levels of that one book**, up to 5 per side, each a positional
array (§3.5). It is the full state
of the book, not a delta: overwrite the stored `bids`/`asks` with these arrays.

**How to treat it**: upsert by `(exchange, market, symbol)`. If the book exists, replace its levels.
If it doesn't, create it. There is no separate "add" message; the first `DEPTH` you receive for a
book is how it enters.

### 3.4 `DEPTH` with `"data": null` — an order book left the feed

```json
{ "type": "DEPTH", "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT", "data": null }
```

The book no longer has a notable level. Usually its last tier-1+ level was filled, cancelled, or
drifted out of range. It also happens when the book loses sync with the exchange or the instrument
is delisted.

**How to treat it**: remove that book from local state **immediately**. Removal is often temporary:
if a notable level reappears, a new `DEPTH` with `data` brings the book back. A removal for a book
you don't have is possible and is a no-op.

### 3.5 Level tuple (entries in `bids` / `asks`)

A level is an **array of 5 numbers in fixed positions**, not an object. Field names would repeat
in every level and roughly double the payload, so they are left out (the same style Binance uses
for its depth levels).

```json
[65432.1, 0.85, 2, 1716680000000, 0.0123]
```

| Index | Name | Type | Meaning |
|---|---|---|---|
| `0` | `price` | number | Price level. |
| `1` | `quantity` | number | Size resting at that price, in base-asset units. |
| `2` | `tier` | integer | Importance, **1–4 inclusive** (4 is the most important). Tier 0 is never sent. Drive visual emphasis from it. |
| `3` | `firstSeenMillis` | integer | Unix epoch **milliseconds** when the level was first seen. Age = `Date.now() - firstSeenMillis`. |
| `4` | `distance` | number | **Fractional** distance from mid-price: `0.0123` means **1.23%**. Rounded to 4 decimals (§3.5.1). |

Read the tuple by index. Decode it into an object at the edge if the rest of the UI prefers named
fields:

```js
const toLevel = ([price, quantity, tier, firstSeenMillis, distance]) =>
  ({ price, quantity, tier, firstSeenMillis, distance });
```

The order is part of the contract. A new field, if ever added, is **appended** at the end;
existing positions never move. Ignore any extra trailing elements.

`bids` is the buy side, `asks` the sell side. Each array is ordered by importance: highest tier
first, then larger notional (`price × quantity`), then closer to mid-price.

Each side has **0 to 5** levels. Either side can be empty, but a non-null `data` always has at
least one level on some side (a book with nothing notable is removed instead). Iterate whatever is
there; don't assume 5.

#### 3.5.1 Formatting `distance`

`distance` arrives as a fraction rounded to **4 decimals**, i.e. a resolution of 0.01%: `0.0123`
means 1.23%. A level very close to mid-price may arrive as `0` or `0.0`. Formatting is the
client's job. For a percent string, multiply by 100 and round at render time:

```js
const pct = (level[4] * 100).toFixed(2); // distance; "1.23" → render "1.23%"
```

Always format with `toFixed`: `0.0007 * 100` is `0.06999999999999999` in floating point. More
than 2 decimals of percent carries no extra information.

Numbers are plain JSON numbers and may use exponent notation for very small or large values
(`1.0E-4`). `JSON.parse` handles that.

### 3.6 Instrument identity — `exchange`, `market`, `symbol`

| Field | Values | Notes |
|---|---|---|
| `exchange` | `"BINANCE"`, `"MEXC"`, `"BYBIT"`, `"ASTER"` (futures only) | More will be added. Treat it as an open set of strings, not a fixed enum. |
| `market` | `"SPOT"`, `"FUTURES"` | |
| `symbol` | e.g. `"BTCUSDT"` | Normalized `BASEQUOTE`. Same spelling as the rules API; never an exchange-native form like `BTC_USDT`. |

The same `symbol` + `market` on two exchanges are **independent books**. Key local state on **all
three** fields; `symbol` + `market` alone merges two exchanges into one flickering row.

```js
const key = (m) => `${m.exchange}:${m.market}:${m.symbol}`;   // "BINANCE:FUTURES:BTCUSDT"
```

This matches the key recommended in [`ticker-list-api.md`](./ticker-list-api.md) §4, so feed rows
line up with picker entries.

Custom rules use the same three fields: a rule covers one book on one exchange. To relate a feed row
to a rule, use the same key. See [`classification-rule-api.md`](./classification-rule-api.md).

### 3.7 Delivery guarantees

- **Gap-free while connected.** The server never skips messages for an open socket: it either
  delivers everything in order or disconnects (§6.1). Messages carry no sequence number because
  none is needed. After any reconnect the new `SNAPSHOT` resets state.
- **At most one `DEPTH` per book per tick.** Changes within a ~100ms window are merged; you get the
  net result.
- **Redundant messages are possible and harmless.** Right after a `SNAPSHOT` you may receive a
  `DEPTH` repeating what the snapshot already showed, or a `DEPTH` with `data: null` for a book the
  snapshot didn't contain. Upsert and remove-if-present handle both; don't treat them as errors.
- **At most one `CLUSTER` per instrument per tick**, with the same harmless redundancy as depth: a
  `CLUSTER` repeating the snapshot, or a `CLUSTER` with `data: null` for an instrument you don't
  hold.
- **Trade alerts are never merged.** Each alert is sent live exactly once, in the tick after it is
  detected; several may arrive in one tick, including several for one symbol. A reconnect replays
  the most recent ones in the `SNAPSHOT` (§3.8.5). Merge by `id` anyway: it makes any repeat harmless.

### 3.8 `TRADE` — a large trade was executed

```json
{
  "type": "TRADE",
  "exchange": "BINANCE",
  "market": "FUTURES",
  "symbol": "SOLUSDT",
  "data": {
    "id": "BINANCE_FUTURES:SOLUSDT:3653778376",
    "side": "SELL",
    "time": 1794931200123,
    "notional": 612455.4,
    "qty": 4380.0,
    "avgPrice": 139.83,
    "firstPrice": 139.91,
    "lastPrice": 139.74,
    "levels": 7,
    "threshold": 500000
  }
}
```

One **taker order** (a market order, or a limit order that crossed the spread) executed for at
least the symbol's threshold. Someone actually paid this much; unlike a depth level, it cannot be
cancelled. A trade alert is an **event, not state**: it is never updated or removed later.

Trade alerts exist for **Binance spot and futures** and **MEXC spot and futures** (MEXC rolling
out). Other exchanges will follow with the same shape. Every session receives every alert: there is no per-user filtering on the server yet,
so filters (exchange, market, symbol, size) are applied in the UI. Custom classification rules do
not affect trades.

`data` is an object with named fields (alerts are rare, so unlike depth levels there is no tuple):

| Field | Type | Meaning |
|---|---|---|
| `id` | string | Stable identity of the alert, the same across reconnects and server restarts. Key and deduplicate by it. **Opaque**: don't parse it. |
| `side` | `"BUY"` \| `"SELL"` | The **aggressor's** side (§3.8.1). |
| `time` | integer | When the trade executed on the exchange, Unix epoch **ms**. Not when it was detected or sent (§3.8.4). |
| `notional` | number | Executed value in the **quote** asset (USDT for every instrument with trade alerts today), 2 decimals. The main size figure. |
| `qty` | number | Executed quantity in the **base** asset (`SOL` above). |
| `avgPrice` | number | Volume-weighted average execution price, `notional / qty`. Computed, so it can carry long decimals: format it (§3.8.6). |
| `firstPrice` | number | Price of the first level the order took. |
| `lastPrice` | number | Price of the last level the order took. Equal to `firstPrice` when `levels` is 1. |
| `levels` | integer ≥ 1 | How many price levels the order took (§3.8.2). |
| `threshold` | number | The minimum notional this symbol needed to alert, in the same quote asset. `notional ≥ threshold` always (§3.8.3). |

New fields may be added to `data` later; ignore fields you don't know.

#### 3.8.1 Side

Every trade has a buyer and a seller. `side` is the side of the one who **crossed the spread** (the
taker):

- `BUY`: the taker bought, consuming asks (offers). Price is pushed up.
- `SELL`: the taker sold, consuming bids. Price is pushed down.

Label it as "bought" / "sold" (or "taker buy" / "taker sell"), not as bullish/bearish.

#### 3.8.2 Sweeps: `levels`, `firstPrice`, `lastPrice`

An order bigger than the best level eats it and continues to the next price, then the next: a
**sweep**. The exchange reports each price level as a separate trade; the server joins them back
into one alert.

- `levels` is the number of distinct price levels taken. Each is a different price, moving in the taker's
  direction: for `BUY` `lastPrice > firstPrice`, for `SELL` `lastPrice < firstPrice`.
- `levels: 1` is one large fill at one price: the order hit one level big enough to absorb it (a
  wall, or hidden size). `firstPrice == lastPrice == avgPrice`.
- `levels > 1` means the order swept the book. Show it (e.g. "swept 7 levels").
- **Price impact** of the sweep, as a fraction (`0.0012` = 0.12%):

  ```js
  const impact = Math.abs(data.lastPrice / data.firstPrice - 1);
  const pct = (impact * 100).toFixed(2);   // "0.12" → "0.12%"
  ```

  It is how far the one order moved the price. A large `levels` with a small impact means a dense
  book; few levels with a large impact means a thin one.

`levels` counts price levels, not fills. On MEXC one order often fills against several resting
orders at the same price; those count as one level.

Limits of what the exchange reports:

- **Binance futures** merges same-price fills over about 100ms, so rarely an alert is two or more
  orders the exchange itself merged. On **Binance spot**, two orders at the same price in the same
  millisecond (one algorithm's child orders) arrive as two alerts. Neither can be told apart from
  the data.
- **MEXC spot** reports which order each fill belongs to, so a sweep is exactly one order. MEXC
  spot also publishes synthetic and self-matched trades; the server drops them and never alerts on
  them.
- **MEXC futures** does not identify the order, so fills of the same side in the same millisecond
  with consecutive trade ids are joined: rarely, two orders placed in the same millisecond become
  one alert. Self-trades (one account on both sides) are dropped.

#### 3.8.3 Size: `notional`, `threshold`

Thresholds differ per symbol: at least $30K on spot and $100K on futures, up to $5M on BTC futures,
so that each symbol alerts at a readable rate. Raw `notional` therefore doesn't compare across symbols: $600K is routine
on BTC and huge on a small coin. Use the **relative size** for emphasis, the way `tier` drives
emphasis for depth:

```js
const relative = data.notional / data.threshold;   // always ≥ 1
```

Suggested buckets (tune freely): `1–2×`, `2–5×`, `5–10×`, `≥ 10×`. Show `notional` itself as the
headline number.

`threshold` is the value the alert was judged against when it fired. Thresholds are server
configuration and may change between releases; with per-user thresholds (planned) it will become the
user's own value. Always read it from the alert, never hardcode it.

#### 3.8.4 Time, delay and order

- `time` is the exchange's execution time. Show age from it (`Date.now() - time`).
- **Delay**: it depends on how the exchange reports a sweep's end.
  - **Binance**: a sweep is only known to be over when that symbol trades again, so an alert
    usually arrives a few hundred ms after `time`; Binance futures sends the last part of a sweep up
    to ~150ms late. On a rarely traded symbol the delay can be several seconds.
  - **MEXC spot**: an order's fills arrive together in one 100ms batch, so the alert follows
    within about 100–200ms.
  - **MEXC futures**: a sweep is judged once no fill has arrived for ~1.5s, so expect about
    1.5–2s.
- **Arrival order is detection order, not execution order.** A futures alert can arrive after a spot
  alert that executed later. Keep your list sorted by `time` (then `id` to break ties), don't just
  prepend.

#### 3.8.5 Snapshot replay and deduplication

Every `SNAPSHOT` carries the **most recent 100 trade alerts** across all exchanges and symbols (fewer
right after a server restart: alerts are kept in memory only).

- **Merge, don't clear.** Add each `TRADE` entry whose `id` you don't have; skip the ones you have.
  Keep alerts you already had that aren't in the snapshot. The ids are stable, so a snapshot after a
  reconnect or a server restart never duplicates anything.
- **Don't notify for snapshot entries.** They are history: put them in the list silently. Only live
  `TRADE` messages may trigger a toast or sound. Otherwise every reconnect, rule edit or
  `SNAPSHOT_REQUEST` would replay up to 100 notifications.
- Alerts that fired while you were disconnected are recovered only if they are still among the
  latest 100. In a normal market that covers roughly the last hour, in a volatile one about 15
  minutes.
- Cap your own list (e.g. a few hundred alerts, or by age). The server never tells you to remove an
  alert.

#### 3.8.6 Presentation notes (suggestions, not contract)

- **Rate**: the thresholds aim at about 120 alerts/hour in total across all exchanges, about 60%
  of them futures. Quiet hours are lower; a sell-off can briefly reach ~400/hour, arriving in
  bursts during sharp moves.
  A list or tape absorbs that; toasts need a user-set minimum (relative size or notional), a mute
  switch and client-side rate limiting.
- **Prices**: `firstPrice` and `lastPrice` are exchange prices and print cleanly. Format `avgPrice`
  with the number of decimals of `firstPrice` / `lastPrice` (or `toPrecision`), never raw.
- **Numbers** may use exponent notation (`2.5E7` for $25M); `JSON.parse` handles it. Format
  `notional` compactly at render time ($612.5K, $25M).
- A useful row: side colour · `exchange` `market` `symbol` · notional · relative size · age, with
  "swept N levels, firstPrice → lastPrice (impact %)" when `levels > 1`.

### 3.9 `CLUSTER` — layered order clusters

```json
{
  "type": "CLUSTER",
  "exchange": "BINANCE",
  "market": "SPOT",
  "symbol": "ARBUSDT",
  "data": {
    "bidClusters": [
      { "priceFrom": 0.07, "priceTo": 0.074, "levelCount": 41,
        "totalNotional": 4512000.0, "totalQuantity": 6.234E7,
        "distance": 0.0269, "firstSeenMillis": 1759667423000,
        "levels": [[0.07, 1600000.0], [0.0701, 1569186.9], [0.0702, 1495726.5]] }
    ],
    "askClusters": []
  }
}
```

One large order is often split across many consecutive price levels. Each level on its own is too
small for a tier, so it never shows in `DEPTH`, but together the levels form one wall. A **cluster**
is such a run: consecutive levels of similar size that, together, stand out clearly from the rest
of that side of the book. Thick books where every level is large (BTC, ETH near the mid) do **not**
produce clusters; only runs that are several times bigger than the side's typical level do.

Clusters are **state, not events**, like depth: a cluster appears, grows or shrinks, and is pulled
or filled. Each `CLUSTER` message carries the instrument's **complete current set** of clusters and
replaces whatever you held for it.

- **Upsert**: `data` is an object. Replace that instrument's clusters with `bidClusters` and
  `askClusters` (either may be empty, never both).
- **Removal**: `"data": null`. The instrument has no clusters any more. Remove it (no-op if absent).

`data.bidClusters` / `data.askClusters`: a few clusters per side (currently at most 3, a server
setting), **nearest to the mid first**. Each cluster:

| Field | Type | Meaning |
|---|---|---|
| `priceFrom` | number | Lowest price in the cluster. |
| `priceTo` | number | Highest price in the cluster. |
| `levelCount` | integer | Number of levels, `levels.length`. Currently 8–200 (server settings: don't validate against them). |
| `totalNotional` | number | Sum of `price × quantity` over the levels, quote asset (USDT), 2 decimals. |
| `totalQuantity` | number | Sum of the quantities, base asset. |
| `distance` | number | Fractional distance of the edge **nearest the mid** from the mid price (0.0269 = 2.69%), 4 decimals, as for depth levels (§3.5.1). **As of the last update** of this cluster: it is not re-sent as the price moves (§3.9.2). |
| `firstSeenMillis` | integer | When the server first saw this cluster, Unix epoch ms. Unchanged by updates; `now − firstSeenMillis` is its age. |
| `levels` | `[price, quantity][]` | The full ladder, ordered from `priceFrom` to `priceTo` (ascending price) on **both** sides. `quantity` is in the base asset. |

Numbers may use exponent notation (`6.234E7`, `7.0E-5`); `JSON.parse` handles it (§3.8.6). Large
quantities are common on low-priced coins.

New fields may be added to `data` or to a cluster later; ignore fields you don't know.

#### 3.9.1 Cluster identity

Clusters have no id. The server treats a cluster as "the same, updated" when its new price range
overlaps the old one by at least half of the shorter range (a server setting). When two clusters
merge, the merged one keeps the identity and `firstSeenMillis` of one you were already sent (of
the older, the smaller `firstSeenMillis`, if you had both); do the same if you need to follow one
across updates (for an open detail view, for example): match it to the cluster on the same side
with the largest overlap (on a tie, the smaller `firstSeenMillis`). `firstSeenMillis` stays the
same for the same cluster.

#### 3.9.2 How often it changes

Clusters move slowly and the server damps the noise. The numbers below are the current server
settings, still being tuned; don't hard-code them:

- A cluster is sent only after it has existed for about **30 s**; with detection running on book
  updates, the first `CLUSTER` arrives about 30–32 s after the wall appears.
- Detection runs at most every **~750 ms** per instrument.
- An existing cluster is re-sent only when its total moved by more than **15%** or its price
  bounds changed. Small jitter in the levels is not sent, and neither is a change of `distance`
  while the price moves: the `levels` and `distance` you hold are as of the cluster's last update
  and may differ from the live book.
- A cluster hovering around the threshold does not flicker: it stays until it falls clearly below.
- A cluster has at most **200 levels**: a longer run is cut there. The rest becomes a cluster of
  its own only if it starts close enough to the mid (currently within 5%).

MEXC and Aster instruments produce no clusters for now (a temporary server
choice). Clusters are still being tuned, and the server can be set to detect without sending, so
handle receiving no `CLUSTER` messages at all.

#### 3.9.3 Alerts

The server sends no separate alert event. Derive it on the client: a cluster that appears on an
instrument **in a live message**, where you held no matching cluster on that side before, is new.
Never alert for `SNAPSHOT` entries: a reconnect, rule edit or `SNAPSHOT_REQUEST` would otherwise
replay every existing cluster as new. A cluster disappearing is just a removal; whether to notify
about it is a product decision, not part of this contract.

A level inside a cluster may also be large enough to appear in `DEPTH` on its own. Both are shown;
that overlap is expected.

### 3.10 `PRICE_SPIKE` / `VOLUME_SPIKE` — a sudden price or volume move

```json
{
  "type": "PRICE_SPIKE",
  "exchange": "BINANCE",
  "market": "FUTURES",
  "symbol": "1000PEPEUSDT",
  "data": {
    "id": "BINANCE_FUTURES:1000PEPEUSDT:PRICE:1795689455628",
    "time": 1795689455628,
    "direction": "UP",
    "pct": 6.34,
    "fromPrice": 0.01012,
    "toPrice": 0.01076,
    "windowSec": 300
  }
}
```

```json
{
  "type": "VOLUME_SPIKE",
  "exchange": "BINANCE",
  "market": "FUTURES",
  "symbol": "1000PEPEUSDT",
  "data": {
    "id": "BINANCE_FUTURES:1000PEPEUSDT:VOLUME:1795689480211",
    "time": 1795689480211,
    "pct": 215.0,
    "prevVolume": 40000.0,
    "volume": 126001.56,
    "windowSec": 300
  }
}
```

A spike alert says that an instrument's **price moved sharply** or its **traded volume jumped**
within the last few minutes. Like `TRADE`, it is an **event, not state**: never updated or removed.
Every session receives every alert (no per-user filtering on the server); filters are applied in
the UI. Custom classification rules do not affect spikes.

Spikes are detected from 1-minute candles. They exist for **Binance futures** only for now; other
venues will follow with the same shape, so don't hard-code the exchange.

**`PRICE_SPIKE`**: the current price is at least the threshold (5% today) away from the lowest
(pump) or highest (dump) price of the last `windowSec` seconds.

| Field | Type | Meaning |
|---|---|---|
| `id` | string | Stable identity; key and deduplicate by it. **Opaque**: don't parse it. |
| `time` | integer | Exchange time of the candle update that raised it, Unix epoch **ms**. |
| `direction` | `"UP"` \| `"DOWN"` | `UP` = pump, `DOWN` = dump. |
| `pct` | number | Signed change in percent, 2 decimals: positive for `UP`, negative for `DOWN`. |
| `fromPrice` | number | The window's low (`UP`) or high (`DOWN`): where the move started. |
| `toPrice` | number | The current price (last trade). |
| `windowSec` | integer | The window the move was measured over (300 = 5 minutes). |

**`VOLUME_SPIKE`**: the quote volume (USDT) traded in the last `windowSec` seconds rose against the
`windowSec` seconds before it, by both a percentage (+200% today) and an absolute amount ($70K
today). Increases only; falling volume is never alerted.

| Field | Type | Meaning |
|---|---|---|
| `id` | string | As above. |
| `time` | integer | As above. Volume is evaluated once a minute, when a candle closes. |
| `pct` | number \| `null` | Increase in percent, 2 decimals. **`null`** when `prevVolume` is 0 (an infinite increase). |
| `prevVolume` | number | Quote volume of the previous window, 2 decimals. |
| `volume` | number | Quote volume of the current window, 2 decimals. |
| `windowSec` | integer | Length of each of the two windows. |

New fields may be added to `data` later; ignore fields you don't know.

#### 3.10.1 How often, and repeats

- A price move alerts once per **step**: a pump that reaches +5% alerts, it stays quiet up to +9.99%,
  and alerts again at +10%. After the move falls back under 4%, the next +5% alerts again. Pumps and
  dumps are independent.
- A volume spike alerts once, then stays quiet until the increase falls back under the threshold:
  one surge does not re-alert every minute.
- No alerts for the first ~10 minutes after a server restart while the candle history refills.
- Thresholds are being tuned; expect a handful of alerts a minute across all instruments at most.

#### 3.10.2 Snapshot replay

Every `SNAPSHOT` carries the **most recent 50 spike alerts** (fewer after a server restart; kept in
memory only), as `PRICE_SPIKE` / `VOLUME_SPIKE` entries. Handle them like `TRADE` replay (§3.8.5):
**merge by `id`, don't clear, don't notify** for snapshot entries. Only live messages may toast.

#### 3.10.3 Presentation notes (suggestions, not contract)

- Price: `symbol  +6.34%  0.01012 → 0.01076  (5m)`, green for `UP`, red for `DOWN`. Format prices
  with the decimals of `fromPrice` / `toPrice`; never round small prices to 2 dp.
- Volume: `symbol  5m vol $40K → $126K (+215%)`; show `pct: null` as `new` or `∞`.
- `1000PEPEUSDT` is how Binance futures names 1000 PEPE; `fromPrice` / `toPrice` are per 1000 coins.

---

## 4. Handling messages

### 4.1 Reference handler

Write one handler per `type` and use it for live messages and snapshot entries alike. The handler
is told whether the message came from a snapshot, so trade alerts can skip notifications:

```js
const key = (m) => `${m.exchange}:${m.market}:${m.symbol}`;

function onEnvelope(msg, fromSnapshot) {
  switch (msg.type) {
    case "DEPTH":
      if (msg.data === null) {
        books.delete(key(msg));                 // left the feed (no-op if absent)
      } else {
        books.set(key(msg), {                   // upsert: create or replace levels
          exchange: msg.exchange, market: msg.market, symbol: msg.symbol,
          bids: msg.data.bids, asks: msg.data.asks,
        });
      }
      break;
    case "CLUSTER":
      if (msg.data === null) {
        clusters.delete(key(msg));              // no clusters any more (no-op if absent)
      } else {
        const before = clusters.get(key(msg));
        clusters.set(key(msg), {                // upsert: replace the instrument's whole set
          exchange: msg.exchange, market: msg.market, symbol: msg.symbol,
          bidClusters: msg.data.bidClusters, askClusters: msg.data.askClusters,
        });
        if (!fromSnapshot) notifyNewClusters(before, msg.data); // §3.9.3
      }
      break;
    case "TRADE":
      if (trades.has(msg.data.id)) break;       // already have it (snapshot replay)
      trades.set(msg.data.id, {
        exchange: msg.exchange, market: msg.market, symbol: msg.symbol, ...msg.data,
      });                                       // keep sorted by time; cap the size (§3.8.5)
      if (!fromSnapshot) notifyTrade(msg);      // toasts/sounds for live alerts only
      break;
    default:
      break;                                    // unknown type: ignore (§4.2)
  }
}

function onMessage(msg) {
  if (msg.type === "SNAPSHOT") {
    books.clear();                              // depth is state: replace it
    clusters.clear();                           // clusters are state too
                                                // trades are history: NOT cleared, merged by id
    for (const entry of msg.data) onEnvelope(entry, true);
  } else {
    onEnvelope(msg, false);
  }
}

ws.onmessage = (e) => onMessage(JSON.parse(e.data));
```

### 4.2 Unknown types

New `type`s will be added without a coordinated frontend release. **Ignore any `type` you don't
recognise**, live or inside `SNAPSHOT.data`. Don't throw, log noisily, or close the socket.

---

## 5. Client → server

There is exactly **one** supported message, sent as a raw string (not JSON):

| Send | Effect |
|---|---|
| `SNAPSHOT_REQUEST` | The server sends a fresh `SNAPSHOT` on its next tick (~100ms). |

```js
ws.send("SNAPSHOT_REQUEST");
```

Use it when local state may have drifted or the UI wants a hard resync (e.g. the order-book panel
is re-opened). Any other message is silently ignored. You don't need it after editing rules; that
snapshot is pushed automatically.

---

## 6. Connection lifecycle

### 6.1 Slow-client eviction

Each session has a bounded send queue: 32 ticks, about 3.2s of backlog. If the client stops reading
(stalled tab, dead network) and the queue fills, the server **disconnects** instead of buffering
without limit or dropping messages. The socket closes, typically with **1001 (GOING_AWAY)**.
Reconnect as for any disconnect; the new snapshot restores state.

### 6.2 Reconnection strategy

1. On `close` (any code) or `error`, reconnect with **exponential backoff** plus jitter (e.g. start
   ~1s, cap ~30s). Never retry in a tight loop.
2. Before reconnecting, make sure the access token is valid; refresh it if needed.
3. On **1008**, check `event.reason`:
   - `"Subscription required"` → **stop** and show the paywall.
   - otherwise → refresh the token, then reconnect. If the refresh fails, send the user to login.
4. After reconnecting, a `SNAPSHOT` arrives automatically. Rebuild from it; don't try to resume.

```js
let backoff = 1000;

function connect() {
  const ws = new WebSocket(`wss://tc-screener.com/ws?token=${encodeURIComponent(getAccessToken())}`);

  ws.onopen = () => { backoff = 1000; };
  ws.onmessage = (e) => onMessage(JSON.parse(e.data));
  ws.onclose = (e) => {
    if (e.code === 1008) {
      if (e.reason === "Subscription required") { showPaywall(); return; }
      refreshTokenThen(connect);
      return;
    }
    setTimeout(connect, backoff + Math.random() * 500);
    backoff = Math.min(backoff * 2, 30000);
  };
}
```

### 6.3 Close codes

| Code | Reason | Meaning | Client action |
|---|---|---|---|
| 1008 | `Missing token` / `Invalid or expired token` | Auth failed at connect | Refresh token, reconnect. Refresh fails → login. |
| 1008 | `Subscription required` | No active trial/subscription | Show paywall. Don't reconnect until the user pays. |
| 1001 | — | Slow-client eviction, or server shutdown/deploy | Reconnect with backoff. |
| 1006 / other | — | Network drop | Reconnect with backoff. |

---

## 7. Quick reference

**Connect**: `wss://<host>/ws?token=<accessJwt>`. Needs an active trial/subscription (admins pass).

**Envelope** (every message except `SNAPSHOT`): `{"type", "exchange", "market", "symbol", "data"}`.

| `type` | `data` | Client action |
|---|---|---|
| `SNAPSHOT` | Array of envelopes, exactly as sent live | Clear depth and cluster state, then handle each entry. Trade and spike alerts are merged by `id`, not cleared, and not notified. |
| `DEPTH` | `{ bids, asks }` | Upsert the `(exchange, market, symbol)` book. |
| `DEPTH` | `null` | Remove that book (no-op if absent). |
| `TRADE` | `{ id, side, time, notional, qty, avgPrice, firstPrice, lastPrice, levels, threshold }` | Add to the alert list if the `id` is new; notify only when live. |
| `CLUSTER` | `{ bidClusters, askClusters }` | Replace the `(exchange, market, symbol)` clusters; alert on a new one only when live. |
| `CLUSTER` | `null` | Remove that instrument's clusters (no-op if absent). |
| `PRICE_SPIKE` | `{ id, time, direction, pct, fromPrice, toPrice, windowSec }` | Add to the spike list if the `id` is new; notify only when live. |
| `VOLUME_SPIKE` | `{ id, time, pct \| null, prevVolume, volume, windowSec }` | Same. |
| anything else | — | Ignore. |

**Identity**: `exchange` (open set), `market` (`SPOT` / `FUTURES`), `symbol` (normalized
`BASEQUOTE`). Key state on all three.

**Levels**: positional arrays `[price, quantity, tier, firstSeenMillis, distance]`: `tier` 1–4,
`firstSeenMillis` epoch ms, `distance` a fraction rounded to 4 decimals (×100 then `.toFixed(2)`
for `%`). 0–5 per side, ordered by importance.

**Trades**: one large taker order. `side` is the aggressor's; `levels > 1` is a sweep from
`firstPrice` to `lastPrice`; relative size is `notional / threshold`; sort by `time`, dedupe by `id`.

**Clusters**: state per instrument; each message is the full set. A few per side (currently ≤ 3),
nearest the mid first; `levels` are `[price, quantity]` ascending from `priceFrom` to `priceTo`.

**Client → server**: `SNAPSHOT_REQUEST` (raw string) forces a resync.

**On disconnect**: reconnect with backoff and rebuild from the pushed `SNAPSHOT`. On 1008 refresh
the token, unless the reason is `Subscription required` (show the paywall).

### TypeScript shapes

```ts
type Market = 'SPOT' | 'FUTURES';

/** Wire tuple: [price, quantity, tier, firstSeenMillis (epoch ms), distance (fraction, 4 dp)] */
type LevelTuple = [
  price: number,
  quantity: number,
  tier: 1 | 2 | 3 | 4,
  firstSeenMillis: number,
  distance: number,
];

interface InstrumentIdentity {
  exchange: string;          // open set, e.g. "BINANCE", "MEXC"
  market: Market;
  symbol: string;            // normalized BASEQUOTE
}

interface DepthData {
  bids: LevelTuple[];        // 0–5, most important first
  asks: LevelTuple[];
}

interface DepthMessage extends InstrumentIdentity {
  type: 'DEPTH';
  data: DepthData | null;    // null = remove the book
}

interface TradeData {
  id: string;                // opaque, stable; dedupe key
  side: 'BUY' | 'SELL';      // aggressor's side
  time: number;              // exchange execution time, epoch ms
  notional: number;          // quote asset (USDT), 2 dp
  qty: number;               // base asset
  avgPrice: number;          // notional / qty; format before display
  firstPrice: number;
  lastPrice: number;         // === firstPrice when levels === 1
  levels: number;            // ≥ 1; > 1 = sweep
  threshold: number;         // notional >= threshold
}

interface TradeMessage extends InstrumentIdentity {
  type: 'TRADE';
  data: TradeData;           // never null
}

interface OrderCluster {
  priceFrom: number;         // lowest price
  priceTo: number;           // highest price
  levelCount: number;        // === levels.length; don't validate a minimum
  totalNotional: number;     // quote asset (USDT), 2 dp
  totalQuantity: number;     // base asset
  distance: number;          // nearest edge from mid, fraction, 4 dp, as of the last update
  firstSeenMillis: number;   // epoch ms; stable for the same cluster
  levels: [price: number, quantity: number][]; // ascending price
}

interface ClusterData {
  bidClusters: OrderCluster[]; // a few (currently ≤ 3), nearest the mid first
  askClusters: OrderCluster[];
}

interface ClusterMessage extends InstrumentIdentity {
  type: 'CLUSTER';
  data: ClusterData | null;  // null = the instrument has no clusters any more
}

/** Any message except SNAPSHOT. Types not handled here must be ignored. */
interface UnknownEnvelope extends InstrumentIdentity {
  type: string;
  data: unknown;
}

interface PriceSpikeData {
  id: string;                // opaque, stable; dedupe key
  time: number;              // exchange time, epoch ms
  direction: 'UP' | 'DOWN';
  pct: number;               // signed percent, 2 dp (negative for DOWN)
  fromPrice: number;         // window low (UP) / high (DOWN)
  toPrice: number;           // current price
  windowSec: number;
}

interface PriceSpikeMessage extends InstrumentIdentity {
  type: 'PRICE_SPIKE';
  data: PriceSpikeData;      // never null
}

interface VolumeSpikeData {
  id: string;
  time: number;
  pct: number | null;        // percent, 2 dp; null when prevVolume is 0
  prevVolume: number;        // quote asset (USDT), previous window
  volume: number;            // quote asset (USDT), current window
  windowSec: number;
}

interface VolumeSpikeMessage extends InstrumentIdentity {
  type: 'VOLUME_SPIKE';
  data: VolumeSpikeData;     // never null
}

type Envelope = DepthMessage | TradeMessage | ClusterMessage | PriceSpikeMessage | VolumeSpikeMessage
  | UnknownEnvelope;

interface SnapshotMessage {
  type: 'SNAPSHOT';
  data: Envelope[];          // same shapes as live messages; never DEPTH or CLUSTER with data: null;
                             // up to 100 TRADE entries (history: merge, don't notify);
                             // up to 50 PRICE_SPIKE / VOLUME_SPIKE entries (same);
                             // CLUSTER entries are state (replace, don't alert)
}

type FeedMessage = SnapshotMessage | Envelope;
```
