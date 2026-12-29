# Aster (Asterdex) exchange: implementation plan

Adds `ASTER_FUTURES`, `DEPTH` stream only, as a new adapter. No spot, trades or klines. First probes ran on 2026-12-29; "measured" below means those.

## What we already know
- **The API is a Binance clone.** Same subscribe frames, depth frames, snapshot body and weight header. Hosts: `fapi.asterdex.com` (REST), `fstream.asterdex.com/ws`.
- **Sync is the Binance futures rule**, `pu == previous u`: no gaps in 16 minutes over the full universe.
- **REST snapshots stitch**, and snapshot + diffs equals a later snapshot level by level. Details: `external-docs/aster/aster-api-contracts.md`.
- **Limits differ.** 200 streams per connection, 4096 bytes per subscribe frame, 10 client messages/s. A 1000-level snapshot costs weight 20 of 2400 per minute.

## Which instruments we keep
- **Eligible:** `TRADING`, `PERPETUAL`, quote `USDT`, and not TradFi. `contractType` and `underlyingType` don't reveal stocks: Aster labels them `PERPETUAL` / `COIN` too.
- **TradFi filter:** drop `symbolType == 1` or a `STOCK` / `ETF` / `Commodities` / `Semiconductor` / `USD1-RWA` tag. The two agree on all 551 USDT perpetuals: 125 dropped, 426 left.
- **Indices:** also drop `BTCDOMUSDT`, which has no tag. This is in the Aster source only, so Binance is unchanged.
- **No spot.** Of 38 pairs that would qualify, only 15 sent a diff in 16 minutes and 8 books are empty.
- **Stablecoins:** `USD1USDT` is already in the shared exclusion list. Expected result: about 424 futures.

## Steps
1. **Finish the research (gate).** With a throwaway client: 200 streams on one connection, a 15-minute gap check across the full universe, a reconnect, error and ping frames, bandwidth, and access from the production host. Write `external-docs/aster/aster-api-contracts.md` and save fixtures to `src/test/resources/aster/`.
2. **Skeleton.** `Exchange.ASTER` (label "Aster"), `Venue.ASTER_FUTURES`, `AsterAdapterConfig`, and a YAML block with `ASTER_ENABLED=false`.
3. **Discovery.** `AsterRestClient`, `AsterInstrumentSource` and their DTOs (Binance's DTO lacks `symbolType` and the tags), tested on the captured `exchangeInfo`, including every exclusion above.
4. **Transport.** `AsterStreamProtocol`: `@depth@500ms`. Reject settings that break a server limit at startup. A bad symbol is acked and then silent, so only the health log shows it.
5. **Sync and recovery.** Aster gets its own classes, modelled on Binance's, as MEXC and Bybit have; Binance code is not touched:
   - `AsterSyncStrategy` + `AsterSyncContext`: the `pu` rule of `BinanceFuturesSyncStrategy`
   - `AsterSnapshotFetcher`, `AsterWeightGuard`, `AsterSnapshotProperties`: request weight 20 at 1000 levels

   Carry over the matching Binance tests, including the clock-skew cases, and replay captured diffs up to a later snapshot.
6. **Integrate and soak.** Skip Aster in `OrderClusterDetector`, as for MEXC. Run locally for 60+ minutes. Pass: active books reach and hold `SYNCED`, no steady resyncs, no 429s. It should take about 4 minutes to fill (110 snapshots/min).
7. **Roll out.** Update `CLAUDE.md`, the progress doc, README and deployment guide, and add a frontend logo.

**Order:** steps 2–5 can be written while step 1's 15-minute check runs. Their replay tests need its fixtures, and steps 4–5 are final only once it passes. Step 6 needs all of them.

## Risks
- **Slow reconnects.** One dropped connection means 200 snapshots, about 2 minutes of request budget.
- **Market-maker noise** like MEXC's is possible. Measure it in step 6 before tuning `max-visible-distance`.

## Later, not in this plan
- Extract code repeated across adapters (event dispatch, buffering, recovery) once more exchanges show what is really common.
