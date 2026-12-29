# Aster (Asterdex) API contracts: instruments and local order book, spot and futures

What the `ASTER_FUTURES` adapter relies on. **Spot is not supported** (§6); its measurements are kept here as the
reason, and in case it is reconsidered. **Everything here was measured on 2026-12-29**
against production with throwaway clients, unless marked *documented*. Fixtures from the same session
are in `src/test/resources/aster/`. All of it is public: no key, no signing.

The API is a Binance clone (frames, paths, headers). §7 lists where it is not.

## 1. Endpoints

| | Spot | Futures |
|---|---|---|
| REST | `https://sapi.asterdex.com/api/v3` | `https://fapi.asterdex.com/fapi/v1` |
| WebSocket | `wss://sstream.asterdex.com/ws` | `wss://fstream.asterdex.com/ws` |
| Depth topic | `<symbol>@depth` (1 s) | `<symbol>@depth@500ms` |

- Spot `/api/v1` returns the same `exchangeInfo` symbols and depth body as `/api/v3`.
- Everything is behind CloudFront. REST gzips on request; the WebSocket accepts `permessage-deflate`.
- **Production host** (`screener12gb`): all four REST calls return 200 in about 0.1 s, and both stream
  hosts upgrade (101).

## 2. Instruments: `GET /exchangeInfo`

Futures is about 0.9 MB plain (38 KB gzipped), spot 0.1 MB.

- 551 futures are `TRADING` / `PERPETUAL` / `USDT`. Another 65 are `SETTLING`; other quotes are `USD1`, `USDC`, `U`.
- **Stocks look like crypto**: `contractType` is `PERPETUAL` for them too. They are told apart by
  `symbolType == 1`, or by a `STOCK` / `ETF` / `Commodities` / `Semiconductor` / `USD1-RWA` tag in
  `underlyingSubType`. The two signs agree on all 551: 125 TradFi, 426 crypto.
- `BTCDOMUSDT` is an index with no marker.
- Futures lists non-ASCII symbols (`币安人生USDT`, `龙虾USDT`), up to 19 UTF-8 bytes.
- Spot has 68 `TRADING` / `USDT` pairs, 38 of them also in the kept futures (80 pairs listed in all). The rest are `TEST*` pairs,
  tokenized stocks (`NVDABUSDT`), stablecoins and spot-only coins.

Kept: 425 futures, minus the shared exclusion list (`USD1USDT`) = **424**.

## 3. REST depth: `GET /depth?symbol=…&limit=…`

```
{"lastUpdateId":8400947287,"E":1798545861150,"T":1798545861100,"symbol":"BTCUSDT","bids":[["48271.52","0.38323"],…],"asks":[…]}
```
`symbol` is present on spot only. `lastUpdateId` is the last update **of that book**, not the venue's
current id: a dead spot pair keeps returning the same old id.

| `limit` | 100 | 500 | 1000 | 5000 |
|---|---|---|---|---|
| Weight, both venues | 5 | 10 | 20 | HTTP 400 `-1130`, and still costs 100 |

- **Budget** (`rateLimits` in `exchangeInfo`): futures 2400/min, spot 6000/min, on separate counters.
- Usage is in the `X-MBX-USED-WEIGHT-1M` header, on errors too.
- Unknown symbol: HTTP 400 `{"code":-1121,"msg":"Invalid symbol."}`, costs a full request.
- 429 / 418 were not provoked. *Documented* as on Binance, with `Retry-After`.

## 4. WebSocket control frames and limits

```
→ {"method":"SUBSCRIBE","params":["btcusdt@depth"],"id":1}
← {"id":1,"result":null}
← {"id": 7, "error": {"code": 2, "msg": "Invalid request: unknown method, …"}}
← {"id": null, "error": {"code": 3, "msg": "Invalid json"}}
```

- Acks and errors lead with `"id"`, not Binance's `"result"` / `"error"`.
- **Acked, then silent:** an unknown symbol and an upper-case topic. No error frame.
- A repeated topic is acked and does not duplicate frames.

| Limit | Exactly | On breach |
|---|---|---|
| Client frame size | 4096 bytes pass, 4097 don't | close `3001 illegal request` |
| Streams per connection | 200 pass, 240 don't | close `3003 subscribed channels exceeds limit` |
| Client messages | *documented* 5/s spot, 10/s futures. A burst of 30 closed spot but passed on futures | close `3002 request frequency exceeds limit` |

The frame limit counts **bytes, not topics**: 170 futures topics fit (3913 bytes) and 200 don't.

**Keep-alive:** the server sends an empty WebSocket PING every few minutes (one per venue in a 400 s
watch) and expects a PONG, which java-websocket sends by itself. It also answers client PINGs. A text
`{"method":"PING"}` is an error.

## 5. Depth frames

```
{"e":"depthUpdate","E":1798546142279,"T":1798546142200,"s":"BICOUSDT","U":733569807956,"u":733569816579,"pu":733569806738,"b":[["0.0066950","111923"]],"a":[]}
```

Same fields in the same order on both venues: `U`, `u`, `pu` come before `b`, `a`. Quantities are
absolute, in base asset; `0` deletes the level.

**Sequence rule: `pu == previous u`, on both venues.** Aster documents `U == previous u + 1` for spot.
That is false: ids are shared by all symbols of a venue, so one symbol's consecutive diffs leave holes.

**Stitching a REST snapshot:** the sync point is the first diff with `U <= lastUpdateId <= u`. On spot
`lastUpdateId` usually equals a diff's `u`, so a diff with `u == lastUpdateId` must be kept.

**Correctness:** snapshot + diffs was compared with a later snapshot of the same book, level by level:
122 comparisons over 12 symbols, all equal (up to 171 diffs apart).

**Full-universe run**, 16 minutes, 425 futures (3 connections) and 38 spot (1 connection):

| | Futures | Spot |
|---|---|---|
| Frames | 653,758 (681/s) | 15,670 (16/s) |
| `pu` gaps | 0 | 0 |
| Frames breaking `U == previous u + 1` | 99.8% | 98.7% |
| Symbols that sent a diff | 425 | 15 of 38 |
| Snapshot id inside a later diff's `[U, u]` | 549 of 549 | 104 of 108 |
| Bandwidth, compressed / plain | 43 / 158 KB/s | 1.2 / 4.7 KB/s |
| Largest frame | 413 levels | 96 levels |

- The 4 spot misses are snapshots taken before that pair's first diff. The adapter buffers a diff before
  it asks for a snapshot, so it does not meet that case. 54 more spot snapshots had no later diff to check.
- No connection dropped by itself. **After a forced reconnect** all 200 futures books on that connection
  had missed diffs, and 7 of the 15 active spot books. Refetching 200 futures snapshots costs weight 4000, so
  one dropped futures connection takes about 2 minutes to recover.

## 6. Why spot is not supported

Of the 38 spot pairs that would qualify, about 14 have a live book. Eight have no levels at all, seven have only one
side, and most of the rest have spreads of 100-1850%. Many of their ids have not moved for a long time. A book syncs only after a diff, so
**these pairs would stay `PENDING` forever**.
Active: `BTC`, `ETH`, `ASTER`, `BNB`, `SOL`, `FORM`, `SKYAI`, `MMT`, `STAR`, `TAG`, `EVAA`, `BIO`, `CYS`, `USD1`.

## 7. Differences from Binance

| | Binance | Aster |
|---|---|---|
| Spot sequence rule | `U <= previous u + 1`, no `pu` | `pu == previous u` |
| Weight of a 1000-level spot snapshot | 50 | 20 |
| Streams per connection | 1024 | 200 |
| Subscribe frame | 400 topics fit | 4096 bytes |
| Error frame | `{"error":…` | `{"id":…, "error":…` |
| Stocks | `TRADIFI_PERPETUAL` | `PERPETUAL`, see §2 |
