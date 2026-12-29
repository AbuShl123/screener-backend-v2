# API Documentation: Orderbook Classification Rules

> **Status**: live in production since 2026-12-29.

## What Changed (Breaking)

A custom rule used to target `(symbol, market)` and apply on every exchange. It now targets
`(exchange, market, symbol)` and applies to that one order book only.

| Before | Now |
|---|---|
| Target: `{ symbol, market }` | Target: `{ exchange, market, symbol }`, all three required. Without `exchange`, `PUT` and `DELETE` return `400`. |
| `GET /api/rules`: one entry per `(symbol, market)` | One entry per `(exchange, market, symbol)`, with a new `exchange` field. The same symbol and market can appear once per exchange. |
| `GET /api/rules/{symbol}/{market}` | `GET /api/rules/{exchange}/{market}/{symbol}` |
| A symbol had to be tracked on any exchange | It must be tracked on **that** exchange and market |
| One rule covered every exchange | One target per exchange. See [Apply to all exchanges, and copy](#apply-to-all-exchanges-and-copy). |

`GET /api/rules/default`, the tier format, tier validation and the 200-target limit are unchanged.

**Rules saved before the release** move to `BINANCE`. The few whose symbol Binance doesn't list move
to the exchanges that do. On every other exchange those tickers return to the default rule.

---

## Background: What Is Orderbook Classification?

A cryptocurrency **order book** is a live list of all open buy (bid) and sell (ask) orders for a
trading pair. Each order has a **price** and a **quantity** (how many coins are being offered at
that price). The backend tracks these order books in real time on every supported exchange.

**Classification** is the process of assigning a **tier** (a visual importance label) to each
price level in the order book. Not every order is interesting — a classification tier helps the
user focus on the most significant price levels.

Each price level is evaluated on two dimensions:

1. **Notional value** (`price × quantity`) — the USD value of the order. Bigger orders are more
   significant.
2. **Distance from mid-price** — how far the order is from the current market price
   (`|levelPrice − midPrice| / midPrice`). Orders closer to the current price are more
   significant. A distance of `0.01` means 1% away from mid-price.

### The Four Tiers

A tier is defined by **two thresholds a level must clear simultaneously**: a **minimum
notional** (size) and a **maximum distance** (proximity to mid-price). The key — and
counter-intuitive — property is the *direction* in which those thresholds move as the tier
number rises: **both** grow together.

| Tier | Min notional (size) | Max distance (proximity) | What it captures |
|------|---------------------|--------------------------|------------------|
| **Tier 1** | lowest | tightest — closest to the spread | Near-spread pressure: a level hugging the current price qualifies even at modest size |
| **Tier 2** | higher | wider | Sizable orders a bit further out |
| **Tier 3** | higher still | wider still | Large orders / walls further from price |
| **Tier 4** | highest | widest | Only astronomically large walls, allowed farthest from price |
| *(Tier 0)* | — | — | Invisible — clears no tier; not sent to the client |

**Do not read this as "Tier 1 = most important, Tier 4 = least important."** The notional
requirement **and** the allowed distance window both *increase* with the tier number. The
intuition: the **closer** an order sits to the current price, the **less size** it needs to
matter (Tier 1); the **farther** away it sits, the **more enormous** it must be to still be
worth showing (Tier 4). Distance erodes relevance unless sheer size overrules it.

A level is assigned a tier only when its notional **and** distance both satisfy that tier's
thresholds. If it qualifies for several tiers, it takes the **highest-numbered** match — so a
$100M order sitting right at the spread resolves to **Tier 4** (the "big wall"
classification), not Tier 1.

---

## The Default Classification Rule

The backend ships with a global default rule used for all tickers that the user has **not**
customised. It has two sub-tables. The live values can always be fetched from
`GET /api/rules/default` (see below).

**Standard tickers** (default thresholds):

| Tier | Min Notional (USD) | Max Distance from Mid |
|------|-------------------|-----------------------|
| 4    | $10,000,000       | 5.0% (`0.05`)         |
| 3    | $1,000,000        | 2.0% (`0.02`)         |
| 2    | $500,000          | 1.0% (`0.01`)         |
| 1    | $200,000          | 0.5% (`0.005`)        |

**High-liquidity tickers** (BTCUSDT, ETHUSDT, SOLUSDT — deeper books, so tighter thresholds):

| Tier | Min Notional (USD) | Max Distance from Mid  |
|------|-------------------|------------------------|
| 4    | $100,000,000      | 2.5% (`0.025`)         |
| 3    | $30,000,000       | 1.0% (`0.01`)          |
| 2    | $10,000,000       | 0.5% (`0.005`)         |
| 1    | $3,000,000        | 0.25% (`0.0025`)       |

A user's custom rule **overrides** the default entirely for one `(exchange, market, symbol)`. Books
without a custom rule always use the default, which is the same on every exchange.

---

## Per-User Custom Rules: How They Work

A user can define their own thresholds for any tracked `(exchange, market, symbol)`. Key points:

- The custom rule **replaces** the default for that book — it is not merged with it.
- Each custom rule must define **all four tiers, 1 through 4** — partial tier sets (e.g. only
  tiers 1+2, or tiers 1+2+3) are rejected. There is no way to override just some tiers and fall
  back to the default for the rest.
- **A rule covers exactly one order book.** `BTCUSDT` futures on Binance and `BTCUSDT` futures on
  Bybit are two books with two independent rules, and so are `BTCUSDT` spot and futures on one
  exchange. A rule on one of them never affects another.
- There is no "all exchanges" rule. The same rule body can be applied to many targets in one request.
- `symbol` is always the normalized `BASEQUOTE` form (e.g. `BTCUSDT`), never an exchange-native
  spelling such as `BTC_USDT`.
- The three fields are the same ones the WebSocket feed sends, so `EXCHANGE:MARKET:SYMBOL` relates a
  feed row to its rule (see [`websocket-feed-api.md`](./websocket-feed-api.md) §3.6).
- **Live effect**: rule edits apply immediately to any already-connected WebSocket session — no
  reconnect needed. Writing a rule (`PUT`/`DELETE`) rebuilds the affected user's classification
  context server-side, retargets every open session for that user, and pushes a fresh snapshot on
  the next broadcaster tick (≤100ms later).

---

## Authentication

All `/api/rules/**` endpoints require a valid **Bearer JWT** in the `Authorization` header —
including `GET /api/rules/default`, which is not in the security allowlist despite returning
non-personalized data:

```
Authorization: Bearer <access_token>
```

The user's identity is always derived from the JWT — the request body never contains a user ID.

**Missing or invalid token**: Spring Security rejects the request before it reaches the
controller, returning an **empty-body `403 Forbidden`** — not `401`, and not the JSON error shape
described below. Treat any `403` with no body as "not authenticated" and prompt a re-login /
token refresh.

---

## Access Requirement (Active Subscription)

`GET /api/rules`, `GET /api/rules/{exchange}/{market}/{symbol}`, `PUT /api/rules`, and `DELETE /api/rules`
additionally require the caller to currently have access (an unexpired free trial **or** a paid
subscription — see the monetization API docs for `AccessState`). This is checked *after*
authentication succeeds, so it's a distinct failure mode from the empty `403` above:

```json
{
  "message": "Active subscription required",
  "status": 403,
  "path": "/api/rules"
}
```

This is a normal, JSON-bodied `403` (unlike the empty-body auth failure) — distinguish the two by
checking for a response body. `ADMIN`-role users always bypass this check.

`GET /api/rules/default` is **not** gated by this check — any authenticated user can view the
default thresholds regardless of subscription state, so the UI can render the "what you'd be
overriding" table even for a lapsed user browsing the paywall.

---

## Base Paths

| Purpose | Base path |
|---------|-----------|
| Default rule info | `/api/rules` |
| User's custom rules | `/api/rules` |
| Active ticker list | `/api/tickers` |
| Enabled exchanges and markets | `/api/exchanges` |

---

## Fetching the Active Ticker List

Before a user can set a rule, the frontend needs to show them which books actually exist.
`GET /api/tickers` returns every instrument the backend tracks, one row per `(venue, symbol)`, where
`venue` combines exchange and market (`BYBIT_FUTURES`). **Each row is one valid rule target.** `PUT`
validates targets against the same set (see [Per-Target Checks](#per-target-checks)) and rejects
anything else.

The full contract (response shape, the `venue` → `exchange` + `market` mapping, and how to build
the rule picker from it) is in [`ticker-list-api.md`](./ticker-list-api.md).

---

## Endpoints

---

### `GET /api/rules/default`

Returns the **server's default classification rule** — the two threshold tables and the list of
symbols that use the high-liquidity table. Requires a valid JWT (see [Authentication](#authentication))
but **not** an active subscription (see [Access Requirement](#access-requirement-active-subscription)) —
any logged-in user can view this, including a lapsed one. Use this to display the default
thresholds in the UI so the user understands what they are overriding.

**Request**: No body, no query parameters.

**Response `200 OK`**:

```json
{
  "normalTiers": [
    { "tier": 4, "minNotional": 10000000, "maxDistance": 0.05   },
    { "tier": 3, "minNotional": 1000000,  "maxDistance": 0.02   },
    { "tier": 2, "minNotional": 500000,   "maxDistance": 0.01   },
    { "tier": 1, "minNotional": 200000,   "maxDistance": 0.005  }
  ],
  "highLiquiditySymbols": ["BTCUSDT", "ETHUSDT", "SOLUSDT"],
  "highLiquidityTiers": [
    { "tier": 4, "minNotional": 100000000, "maxDistance": 0.025  },
    { "tier": 3, "minNotional": 30000000,  "maxDistance": 0.01   },
    { "tier": 2, "minNotional": 10000000,  "maxDistance": 0.005  },
    { "tier": 1, "minNotional": 3000000,   "maxDistance": 0.0025 }
  ]
}
```

**Field meanings**:
- `normalTiers` — tier thresholds that apply to all tickers **not** in `highLiquiditySymbols`
- `highLiquiditySymbols` — symbols that use the tighter `highLiquidityTiers` table
- `highLiquidityTiers` — tier thresholds for the high-liquidity symbols (tighter notional and
  distance requirements because those books are deeper and spreads are tighter)
- `tier` — integer 1–4
- `minNotional` — minimum USD notional (`price × quantity`) a level must have to match this tier
- `maxDistance` — maximum fractional distance from mid-price a level must be within to match this
  tier (`0.05` = 5%)

---

### `GET /api/rules`

Returns **all custom rules** the authenticated user has configured, one entry per
`(exchange, market, symbol)`, in no particular order.

**Request**: No body, no query parameters.

**Response `200 OK`**:

```json
[
  {
    "exchange": "BINANCE",
    "market": "FUTURES",
    "symbol": "BTCUSDT",
    "tiers": [
      { "tier": 4, "minNotional": 5000000, "maxDistance": 0.04  },
      { "tier": 3, "minNotional": 1000000, "maxDistance": 0.02  },
      { "tier": 2, "minNotional": 500000,  "maxDistance": 0.01  },
      { "tier": 1, "minNotional": 200000,  "maxDistance": 0.005 }
    ]
  },
  {
    "exchange": "BYBIT",
    "market": "FUTURES",
    "symbol": "BTCUSDT",
    "tiers": [
      { "tier": 4, "minNotional": 4000000, "maxDistance": 0.03 },
      { "tier": 3, "minNotional": 800000,  "maxDistance": 0.02 },
      { "tier": 2, "minNotional": 300000,  "maxDistance": 0.015 },
      { "tier": 1, "minNotional": 100000,  "maxDistance": 0.01 }
    ]
  }
]
```

Returns an **empty array** `[]` if the user has no custom rules configured.

**Field meanings**:
- `exchange` — exchange id, as in `/api/exchanges` and the feed: `"BINANCE"`, `"MEXC"`, `"BYBIT"` or
  `"ASTER"` (futures only) today. More will be added, so treat it as an open set of strings.
- `market` — `"SPOT"` or `"FUTURES"`
- `symbol` — trading pair, always uppercase (e.g. `"BTCUSDT"`)

A rule stays in this list when its ticker is delisted or its exchange is switched off. It has no
effect then, and `DELETE` still removes it.

**Tier fields**:
- `tiers` — list of tier definitions (may be returned in any order; sort by `tier` descending for
  display)
- `tier` — integer 1–4
- `minNotional` — minimum USD notional for a level to match this tier
- `maxDistance` — maximum fractional distance from mid-price for a level to match this tier

---

### `GET /api/rules/{exchange}/{market}/{symbol}`

Returns the custom rule for **one specific book**, or `404` if none is configured. Example:
`GET /api/rules/BINANCE/FUTURES/BTCUSDT`.

**Path parameters**:
- `exchange` — e.g. `BINANCE` (case-insensitive)
- `market` — `SPOT` or `FUTURES` (case-insensitive)
- `symbol` — e.g. `BTCUSDT` (case-insensitive; normalised to uppercase internally)

**Response `200 OK`**:

```json
{
  "exchange": "BINANCE",
  "market": "FUTURES",
  "symbol": "BTCUSDT",
  "tiers": [
    { "tier": 4, "minNotional": 5000000, "maxDistance": 0.04  },
    { "tier": 3, "minNotional": 1000000, "maxDistance": 0.02  },
    { "tier": 2, "minNotional": 500000,  "maxDistance": 0.01  },
    { "tier": 1, "minNotional": 200000,  "maxDistance": 0.005 }
  ]
}
```

**Response `404 Not Found`**: the user has not configured a rule for this book. The default rule
applies — this is not an error state, just an absence of an override.

---

### `PUT /api/rules`

**Creates or replaces** custom rules for one or more books. This is a **bulk upsert**: one call
can apply the same rule to many books, or apply different rules to different books.

**Semantics**: for each `(exchange, market, symbol)` target, the existing rule (if any) is **completely
replaced** by the new tier set. This is not a patch — the entire tier set is overwritten
atomically. Every request must supply all four tiers (1 through 4); there is no way to update a
subset of tiers and leave the rest untouched.

**Request `Content-Type: application/json`**:

```json
{
  "assignments": [
    {
      "rule": {
        "tiers": [
          { "tier": 4, "minNotional": 5000000, "maxDistance": 0.04  },
          { "tier": 3, "minNotional": 1000000, "maxDistance": 0.02  },
          { "tier": 2, "minNotional": 500000,  "maxDistance": 0.01  },
          { "tier": 1, "minNotional": 200000,  "maxDistance": 0.005 }
        ]
      },
      "targets": [
        { "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT" },
        { "exchange": "BINANCE", "market": "FUTURES", "symbol": "ETHUSDT" },
        { "exchange": "BYBIT",   "market": "SPOT",    "symbol": "SOLUSDT" }
      ]
    }
  ]
}
```

The `assignments` array allows **multiple rule+targets pairs in one call**. Each entry applies one
rule body to all of its targets. To set different rules for different books, send multiple
assignments:

```json
{
  "assignments": [
    {
      "rule": {
        "tiers": [
          { "tier": 4, "minNotional": 5000000, "maxDistance": 0.04 },
          { "tier": 3, "minNotional": 1000000, "maxDistance": 0.03 },
          { "tier": 2, "minNotional": 500000,  "maxDistance": 0.02 },
          { "tier": 1, "minNotional": 100000,  "maxDistance": 0.01 }
        ]
      },
      "targets": [
        { "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT" }
      ]
    },
    {
      "rule": {
        "tiers": [
          { "tier": 4, "minNotional": 500000, "maxDistance": 0.04 },
          { "tier": 3, "minNotional": 200000, "maxDistance": 0.03 },
          { "tier": 2, "minNotional": 80000,  "maxDistance": 0.02 },
          { "tier": 1, "minNotional": 30000,  "maxDistance": 0.01 }
        ]
      },
      "targets": [
        { "exchange": "BYBIT", "market": "FUTURES", "symbol": "BTCUSDT"  },
        { "exchange": "MEXC",  "market": "SPOT",    "symbol": "DOGEUSDT" }
      ]
    }
  ]
}
```

**Response `200 OK`**: empty body — the upsert succeeded.

#### Apply to all exchanges, and copy

Both are frontend features built on this endpoint. Send **one assignment** with the figures, and one
target per venue. For example, copying the Binance futures figures for `BTCUSDT` to other venues:

```json
{
  "assignments": [
    {
      "rule": { "tiers": [ /* the four tiers being copied */ ] },
      "targets": [
        { "exchange": "BYBIT", "market": "FUTURES", "symbol": "BTCUSDT" },
        { "exchange": "MEXC",  "market": "FUTURES", "symbol": "BTCUSDT" },
        { "exchange": "ASTER", "market": "FUTURES", "symbol": "BTCUSDT" }
      ]
    }
  ]
}
```

- **Send only venues that list the symbol.** One untracked target rejects the whole request, and
  nothing is saved. Take the venues from the `/api/tickers` rows for that symbol.
- **Existing rules on the target venues are overwritten.**
- **Some coins have different symbols on different exchanges**: `1000PEPEUSDT` on Binance futures is
  `PEPEUSDT` on MEXC futures. Matching by symbol skips such pairs. This is an accepted limitation.

---

### `DELETE /api/rules`

**Removes** the user's custom rule for one or more books, resetting them to the default rule.
Rules for the same symbol on other exchanges stay. Deleting a rule for a book that has no custom rule
is a **no-op** (returns `200`, not `404`). The operation is idempotent.

**Request `Content-Type: application/json`**:

```json
{
  "targets": [
    { "exchange": "BINANCE", "market": "FUTURES", "symbol": "BTCUSDT" },
    { "exchange": "BYBIT",   "market": "SPOT",    "symbol": "SOLUSDT" }
  ]
}
```

**Response `200 OK`**: empty body — the delete succeeded (or there was nothing to delete).

---

## Validation Rules & Error Responses

All validation is applied **before** any database write. If any check fails, the **entire request**
is rejected with `400 Bad Request` and a human-readable message. No partial application occurs.

### Per-Tier Checks

| Check | Rejection condition |
|-------|---------------------|
| `tier` in range | `tier` not in `[1, 4]` |
| No duplicate tiers within a rule | Two entries with the same `tier` number in one assignment |
| All four tiers present | Any of tiers `1, 2, 3, 4` is missing — e.g. `{1, 2, 3}` or `{1, 2}` are both rejected. Rule: exactly 4 distinct tiers, 1 through 4 |
| `minNotional` non-negative | `minNotional < 0` |
| `maxDistance` positive and within price filter | `maxDistance ≤ 0` or `maxDistance > 0.1` |
| Rule has at least one tier | `tiers` is empty or missing |

> **Why is `maxDistance` capped at `0.1`?** The backend only retains price levels within 10% of
> the mid-price. Any threshold above `0.1` could never match any level, so the backend rejects
> it upfront instead of storing a rule that silently does nothing.

> **Why must every rule define all four tiers?** A partial tier set (e.g. only tiers 1 and 2)
> would leave tiers 3 and 4 unresolvable for that ticker — orders that should be classified at
> those tiers would silently fall through. Requiring full coverage means a custom rule always
> produces an unambiguous classification, the same guarantee the default rule provides.

### Per-Target Checks

| Check | Rejection condition |
|-------|---------------------|
| All fields present | `exchange`, `market` or `symbol` is missing |
| Known `exchange` and `market` | An unknown value. The message is the generic `"Malformed JSON request body"`. |
| Symbol is tracked on that exchange and market (`PUT` only) | It isn't in `/api/tickers` for that venue: delisted, a typo, listed only on another exchange, or a market the exchange doesn't have (`ASTER` + `SPOT`). Message: `"PEPEUSDT is not tracked on BYBIT SPOT"`. |

`DELETE` skips the last check, so a rule for a delisted ticker can still be removed.

In JSON bodies, send `exchange` and `market` in uppercase.
Symbols are normalised to uppercase, so `"btcusdt"` and `"BTCUSDT"` are treated identically.

### Request-Level Checks

| Check | Rejection condition |
|-------|---------------------|
| Total targets per request | More than 200 targets in one `PUT` (summed over all assignments) or `DELETE` |

### HTTP Error Shapes

All `4xx` errors return a JSON body:

```json
{
  "message": "maxDistance must be in (0, 0.1]: got 0.2",
  "status": 400,
  "path": "/api/rules"
}
```

| Status | Meaning |
|--------|---------|
| `400 Bad Request` | Validation failure — `message` contains a human-readable description |
| `403 Forbidden` (empty body) | Missing or invalid JWT — rejected by Spring Security before reaching the controller, so there is no JSON body |
| `403 Forbidden` (JSON body, `"Active subscription required"`) | Valid JWT, but no active trial/paid access — all endpoints except `GET /api/rules/default` |
| `404 Not Found` | Only from `GET /api/rules/{exchange}/{market}/{symbol}` when no rule exists |

---

## Practical Notes for the Frontend

- **Live effect**: rule edits apply to already-connected sessions immediately — no page reload or
  reconnect needed. The user should see their feed retarget within ~100ms of a successful
  `PUT`/`DELETE`.
- **Every `/api/rules/**` call needs a JWT**, including `GET /api/rules/default`. A `403` with no
  body means "not authenticated"; a `403` with a JSON body means "authenticated but access has
  lapsed" — handle these two differently (re-login vs. show paywall).
- **Symbols are always uppercase**: normalise user input before sending.
- **Markets**: only `"SPOT"` and `"FUTURES"` are valid — no other values accepted.
- **Key rules by all three fields**, e.g. `${exchange}:${market}:${symbol}`. Keying by symbol and market
  alone would merge rules of different exchanges.
- **Muted tickers are separate** from rules and are not affected by this change.
- **MEXC shows levels only close to the mid-price**, well inside the 10% limit. A MEXC rule with a wider
  `maxDistance` is accepted, but the extra distance has no effect.
- **`minNotional` is USD**: collect and send as a plain number (`5000000` for $5M). No formatting
  in the JSON body.
- **`maxDistance` is a fraction**: `0.05` = 5%. Display as a percentage in the UI and divide by
  100 on submit.
- **Tier array order in the request does not matter**: the backend sorts internally.
- **Active ticker list**: `GET /api/tickers` returns one row per tracked `(venue, symbol)`. Use it
  to populate the ticker picker and to check that a venue lists a symbol before submission
  (see [`ticker-list-api.md`](./ticker-list-api.md)).
- **Showing default thresholds**: call `GET /api/rules/default` once on load and display the
  relevant table (normal or high-liquidity) alongside the custom-rule form so the user can see
  what they are overriding.
