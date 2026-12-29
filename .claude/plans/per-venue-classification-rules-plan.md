# Per-venue classification rules: backend plan

Today a custom rule targets `(symbol, market)` and applies on every exchange. After this change it
targets `(exchange, market, symbol)`: a user can set thresholds for `BTCUSDT` on Bybit futures
without touching Binance or MEXC.

**Scope**: the backend and the API contract the frontend will build against. The UI is a separate job
with its own design.

**Status**: backend and frontend released to production on 2026-12-29 (§7). The migration gave the expected
75 Binance, 3 MEXC and 1 Bybit rules. Left: save and revert one rule on production.
Branch: `feature/abu-per-venue-rules`.

## 1. Assessment

**Small to medium, low risk.** The pipeline already separates venues: classification state, feed
entries and WebSocket messages are all keyed by `feedKey` (`BINANCE:SPOT:BTCUSDT`). Only the rule
lookup uses the exchange-free `ruleKey` (`BTCUSDT:SPOT`). The core of the work is to look rules up by
`feedKey` too, and to store the exchange with each rule.

| Area | Size | What changes |
|---|---|---|
| DB | 1 migration | New `exchange` column, wider unique key, existing rules assigned to an exchange |
| Rule API (`analysis/rule/`) | ~6 files | `exchange` in targets and responses, queries, validation |
| Classifier and feed | ~4 files, a few lines each | Lookup and filter by `feedKey` |
| Identity (`Instrument`, `InstrumentRegistry`) | 2 files | `ruleKey` removed, tracked check per venue |
| Tests | 6 to 7 classes | New keys; two tests that assert the old behaviour are inverted |
| Docs | ~6 files | API contracts, architecture, progress doc, `CLAUDE.md` |

**Hot path cost: none.** Per book update and connected custom user it is still one `HashMap` lookup by
a precomputed string. A user who configures one venue instead of all of them causes less work.

**Unaffected**: `UserFeedRegistry` (live rule updates), entitlement, and the trade, cluster and spike
channels, which don't use rules.

## 2. Decisions

1. **A rule always names one exchange.** There is no "all exchanges" rule in the database. The
   alternative, a nullable `exchange` meaning "all", needs precedence between two matching rules, and
   a user could not return one exchange to the defaults while the "all" rule exists.
2. **"Apply to all exchanges" and "copy" are frontend features.** Copying takes one coin's figures
   from one venue to other venues that list the same coin. Both send more targets with the same
   figures through the existing bulk `PUT /api/rules`; one coin has at most seven venues, far below
   the 200-target limit.
3. **Existing rules move to Binance.** A rule whose symbol Binance doesn't list moves to the exchange
   or exchanges that do list it. A rule for a symbol listed nowhere is deleted.
4. **One key.** `feedKey` replaces `ruleKey` for rule lookup, and `ruleKey` is deleted. Its format is
   spelled in one static helper, used by both `Instrument.of` and `buildRuntimeRule`. If the two
   drifted apart, custom rules would silently stop matching.
5. **Two columns, `exchange` and `market`**, not one `venue` column. The API and the feed already use
   the two fields, and `market` keeps its stored values.
6. **`maxDistance` stays limited to 10% on every exchange.** MEXC shows levels only within its much
   smaller `max-visible-distance`, and a wider MEXC rule is still accepted.
7. **An exchange added later starts with the default tiers** for everyone.

## 3. Database: `V16__classification_rules_per_exchange.sql`

### Production data, checked 2026-12-29

79 rules (316 tier rows) from 2 users, covering 56 `(symbol, market)` pairs. Each pair was matched
against the live listings of all four exchanges, using the adapters' own eligibility filters:

| Pairs | Listed on | Migration |
|---|---|---|
| 52 pairs (75 rules) | Binance | `BINANCE` |
| `FILECOINUSDT` futures | MEXC | `MEXC` |
| `PEPEUSDT` futures | MEXC | `MEXC` |
| `PUMPFUNUSDT` futures | MEXC and Bybit | One rule on each |
| `LYNUSDT` futures | Nowhere: Binance is delisting it (`SETTLING`) | Deleted |

The first three exceptions are Binance's `FILUSDT`, `1000PEPEUSDT` and `PUMPUSDT` under other names.

### Migration

SQL cannot ask an exchange what it lists, so the exceptions are written out:

```sql
ALTER TABLE classification_rules ADD COLUMN exchange VARCHAR(255);
ALTER TABLE classification_rules DROP CONSTRAINT IF EXISTS uq_rule_tier;

DELETE FROM classification_rules WHERE symbol = 'LYNUSDT' AND market = 'FUTURES';

UPDATE classification_rules
   SET exchange = CASE
       WHEN market = 'FUTURES' AND symbol IN ('FILECOINUSDT', 'PEPEUSDT', 'PUMPFUNUSDT') THEN 'MEXC'
       ELSE 'BINANCE' END;

INSERT INTO classification_rules (id, user_id, exchange, symbol, market, tier_no,
                                  min_notional, max_distance, created_at, updated_at)
SELECT gen_random_uuid(), user_id, 'BYBIT', symbol, market, tier_no,
       min_notional, max_distance, created_at, updated_at
  FROM classification_rules
 WHERE symbol = 'PUMPFUNUSDT' AND market = 'FUTURES' AND exchange = 'MEXC';

ALTER TABLE classification_rules ALTER COLUMN exchange SET NOT NULL;
ALTER TABLE classification_rules
    ADD CONSTRAINT uq_rule_tier UNIQUE (user_id, exchange, market, symbol, tier_no);
```

Expected result on this data: 79 rules again (75 Binance, 3 MEXC, 1 Bybit).

- **Repeat the listing check just before the release** and adjust the exceptions. A rule saved or a
  coin delisted in the meantime would otherwise end up on the wrong exchange.
- **What the two users will notice**: their thresholds stay on Binance, while the same tickers on
  MEXC, Bybit and Aster return to the default tiers.
- **Going back**: the old jar cannot save rules after V16, because it doesn't fill `exchange`. Take a
  `pg_dump` of the table before the release. Going back means restoring it and undoing V16.

## 4. API contract

A target and a rule response both gain a required `exchange`, with the same values as
`/api/exchanges` and the feed:

```json
{ "exchange": "BYBIT", "market": "FUTURES", "symbol": "BTCUSDT" }
```

- `PUT` / `DELETE /api/rules`: a target without `exchange` gets `400`.
- `GET /api/rules`: one entry per `(exchange, market, symbol)`.
- `GET /api/rules/{symbol}/{market}` becomes `/{exchange}/{market}/{symbol}`. Our frontend doesn't
  call it.
- `PUT` checks that this exchange tracks the symbol on this market. The message names all three:
  `PEPEUSDT is not tracked on BYBIT SPOT`. A pair that cannot exist (`ASTER` + `SPOT`) gets the same
  `400`.
- `DELETE` still accepts untracked targets, so a rule for a delisted ticker can be removed.
- `GET /api/rules/default` and the 200-target limit don't change.

The contract doc must also tell the frontend, for "apply to all" and "copy":

- **One untracked target rejects the whole request.** Send only the venues that list the symbol,
  according to `/api/tickers`.
- **The same coin can have different symbols**: `1000PEPEUSDT` on Binance futures is `PEPEUSDT` on
  MEXC futures. "Apply to all" and "copy" match by symbol and skip such pairs. This is an accepted
  limitation.

## 5. Steps

1. **Identity.** Add static `Instrument.feedKey(Exchange, Market, String symbol)` and use it in
   `Instrument.of`. In `InstrumentRegistry`, keep a set of feed keys and change the check to
   `isTracked(exchange, market, symbol)`.
2. **Persistence.** V16, the `exchange` field on `ClassificationRuleEntity`, and the exchange in both
   repository queries. The delete stays a bulk `@Modifying` query, for the reason in its javadoc.
3. **Rule API.** `TargetDto`, `RuleResponse`, the controller path, and grouping, validation and
   `buildRuntimeRule` in `ClassificationRuleService`.
4. **Classifier.** `OrderBookClassifier.process` calls `ruleFor(inst.feedKey())`.
5. **Feed.** `DepthChannel` filters live bodies and the merged snapshot by `feedKey`. A user with a
   Binance `BTCUSDT` spot rule then gets that book from their personal feed, and MEXC's and Bybit's
   from the global one.
6. **Clean up.** Delete `Instrument.ruleKey` and fix the javadocs that call rules
   exchange-independent (`Venue`, `UserClassificationRules`, `UserClassificationContext`, others).
7. **Frontend contract** (written; the code must match it). `classification-rule-api.md`,
   `websocket-feed-api.md` §3.6 and `ticker-list-api.md` §3 to §4. After the release, remove their notes
   that the contract is not live yet.
8. **Internal docs.** Architecture doc §8.1, `multi-exchange-progress.md` (decision 10), `CLAUDE.md`.

Steps 1 to 6 ship as one change: between them, stored and looked-up keys would not match.

## 6. Tests

- **Classifier**: a rule for one exchange classifies only that book; the same symbol elsewhere has no
  personal entry. Two exchanges with different rules give different tiers.
- **`DepthChannel`**: only the configured venue leaves the global feed, live and in the snapshot.
- **Rule service**: missing exchange, symbol tracked on another exchange only, `ASTER` + `SPOT`, and
  a saved rule whose runtime key equals the instrument's `feedKey`.
- **Migration**: run V16 on a local PostgreSQL holding old-style rules for all five cases in §3,
  because no automated test covers migrations. Check the result, the unique key and that the app
  starts.
- **By hand**: with a session open, save a rule for one exchange, see only that book change, then
  delete it and see the defaults return.

## 7. Release

Both projects are finished first, then deployed together: backend, then frontend right after. The
backend needs no fallback for a missing `exchange`. In the short window between the two, and in tabs
opened before the release until they are reloaded, saving or reverting a rule fails with `400`. The
live feed and existing rules keep working.

1. Repeat the listing check from §3 and adjust the exceptions in V16.
2. `pg_dump` the `classification_rules` table.
3. Deploy the backend and check the migrated rule counts per exchange.
4. Deploy the frontend, then save and revert one rule on one exchange.

## 8. Out of scope

- The UI.
- Different **default** tiers per exchange. Defaults stay global.
- Per-venue mutes, and per-user trade, cluster or spike thresholds.
