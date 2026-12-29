# Binance disconnects and server choice

Status: cause of the disconnects found; compression deployed with Binance and Bybit on, Binance TRADE off, peak hours still to be checked. Last updated 2026-12-28.

## 1. Context

**Machines** (the client pays for both)

| | Screener machine | machine8gb |
|---|---|---|
| Login | `ssh screener` | `ssh machine8gb` |
| Location | Japan | France (to confirm) |
| Size | 2 cores / 2GB | 4 cores / 8GB |
| Runs | Backend, frontend, PostgreSQL, Nginx | The client's AI-written crypto programs |
| Our access | Write access, restarts allowed | Read-only |

**The problem.** After the TRADE and KLINE streams were added and all 3 exchanges were on, Binance
WebSocket sessions (mostly futures) started disconnecting constantly in production. With Bybit and
MEXC off, leaving only Binance depth, trades and klines on both venues, the disconnects stopped.
Production has been left in that Binance-only state since 2026-12-28.

**What we know**
- The problem depends on load, but the cause is not proven.
- The dev PC has had the same disconnects with plenty of spare CPU, so more hardware may not be the cure.
- In the 2026-11-27 benchmark the backend used about 0.4 of a core with no clients, on a 24-core PC.
  A VPS core may be much slower.
- All exchanges share 2 shards, and `DisruptorMarketEventPublisher` claims with a blocking
  `rb.next()`: a full ring stalls the threads that read the sockets.
- Each disconnect triggers book resyncs, which add load (`.claude/docs/pipeline-benchmark-2026-09-08.md`, §4).

**What the client uses machine8gb for.** An AI agent collects crypto data there and answers questions
like "What happened in crypto last night?". We suspect it reads the same exchange streams as the
Screener. The machine is reportedly heavily used already.

## 2. Goals

1. Find the cause of the disconnects and run all 3 exchanges stably.
2. Learn what machine8gb runs and how much capacity it has left.
3. Use both results to choose the hosting:

| Option | Current view |
|---|---|
| 1. Keep both machines | Fine if code or config fixes the problem |
| 2. Move the Screener to machine8gb | Weakest: already busy, and far from the exchanges |
| 3. One powerful machine for both | Possible, but puts an AI agent next to payments, user data and secrets |
| 4. New machine for the Screener, keep machine8gb | Good, but costs the most |
| 5. Upgrade the Japan machine to about 4 cores / 8GB | Preferred if hardware is the limit |

Longer-term idea: a Screener API could replace the client's data collection. It does not require
sharing a machine, but needs stored history; today we keep only recent alerts in memory.

## 3. Rules

- **Screener machine:** back up the env file and jar before the first change. Every change must be reversible.
- **Restarts** briefly interrupt users: books need minutes to sync, spike alerts about 10 minutes.
- **machine8gb:** no installs, file writes, restarts or test programs. Don't open secrets or API keys.
- **Code changes** are shown to the owner before they are deployed.

## 4. Track 1: disconnects (Screener machine)

1. **Read the evidence, no changes.** Close codes and times per stream, health lines, GC log, memory,
   swap, CPU steal, OOM kills. Compare before and after Bybit and MEXC were turned off.
2. **Record a baseline** on Binance only: CPU per thread, memory, swap, socket receive queues, ring backlog.
3. **Reproduce, one change per run.** Add MEXC depth, then MEXC trades, then Bybit, then everything.
   About 30-60 minutes each, stopping early once the failure is clear.
4. **Test each suspect:**

| Suspect | Evidence that would confirm it |
|---|---|
| CPU | Saturated cores or high steal just before a disconnect |
| Memory | Swapping or GC allocation stalls at the same moment |
| Blocking ring | Ring full and socket receive queues growing, on several exchanges at once |
| Network | Drops or retransmits while CPU, memory and ring are healthy |
| Resync storm | One disconnect followed by recovery load, then more disconnects |

5. **Fix the proven cause.** Candidates: JVM or shard settings, non-blocking publish with book resync,
   separating exchanges, lighter MEXC load, or a bigger machine.
6. **Verify.** All exchanges on for 24 hours, including peak hours, with no recurring Binance disconnects.

## 5. Track 2: machine8gb (read-only, in parallel)

1. Confirm specs, location, uptime, load, memory, swap and disk.
2. List services, containers, cron jobs and top processes. Find what uses the resources and why.
3. Read the client's programs: which exchanges and streams they use, what they store, and how the AI
   agent gets its answers.
4. Judge whether there is room for the Screener, and whether a Screener API could replace the collector.
5. Before hosting in France is considered, test exchange access and connection stability from there.
   This means running a process on the machine, so it needs the client's separate OK.

## 6. Result

A short report with the proven cause, the fix, spare capacity on both machines, and a hosting
recommendation with monthly prices.

## 7. Open questions

- Can the Screener be restarted at any time, or only in quiet hours?
- If a test run brings the disconnects back, should production return to Binance only afterwards? (Proposed: yes.)
- What does each machine cost per month, and can the Japan provider upgrade in place?

## 8. Findings

### Track 1: disconnects (tested 2026-12-28 local time, 2026-12-27 19:50-20:30 UTC)

**Cause: the Japan machine's inbound link is capped at 10 Mbit/s, and all exchanges together need more.** Streams fall
behind and Binance closes the connections (code 1006). CPU, memory, GC and the ring are not the cause.

**Evidence**
- `sar` shows inbound traffic flat at about 1,224 kB/s (10 Mbit/s) for most of the days checked. Nothing on the machine
  shapes traffic, and downloads from Cloudflare stop at the same rate.
- Binance only, link starved by 40 downloads: 14 closes in 150 s, after 0 in the previous 65 min. The packet capture shows
  FIN and RST coming from Binance. With only 4 downloads there were no closes: Binance's streams still got their share.
- During the December storms: CPU about 90% idle, steal 0.1%, no allocation stalls, ring never below 64,950 free of 65,536.
- 25,467 closes on `BINANCE_FUTURES/DEPTH` in 20-27 December, against 102 on spot depth.

**What made it worse in our code**
- Streams were not compressed. Binance and Bybit support `permessage-deflate`; MEXC does not.
- REST snapshots were not gzipped (30-62 KB instead of 7-10 KB). One futures disconnect refetches about 170 of them, about
  5 s of the whole link.

**Test runs** (Binance, MEXC futures and Bybit on; Sunday evening, a quiet time)

| Run | Inbound after sync | Closes | Futures books at the end |
|---|---|---|---|
| A. Old jar, 5 min | 9-10 Mbit/s | 3 | 368/514 |
| B. Stream compression, 7 min | 6-9 Mbit/s | 0 | 514/514 |
| C. Streams and snapshots compressed, 10 min | 6-7 Mbit/s | 0 | 514/514 |

CPU was about 12% busy in run C. MEXC spot was off in every run.

**Limits.** The runs were short and off-peak. The 27 November benchmark (Friday 15:10 UTC) had about twice the message rate,
so the peak need is roughly 11-13 Mbit/s compressed and 20 uncompressed (estimate). Compression alone is probably not enough.

**Next**
1. Ask the Japan provider for a faster port (50-100 Mbit/s). More CPU or RAM is not needed for this problem.
2. Review and commit the code (deployed, still uncommitted): `InflateExtension`, `screener.websocket.compression` (`WS_COMPRESSION_ENABLED`), REST gzip.
3. Run all exchanges for 24 hours on a weekday (step 6).

**Deployed 2026-12-27 20:45 UTC** (owner's decision): the new jar with Binance and Bybit on, MEXC off. First 10 minutes:
all books synced, 0 closes, 5.5-6.3 Mbit/s inbound once synced. Not yet seen at a weekday peak (13:00-17:00 UTC).
- Rollback jar: `/opt/screener/backups/app-20261227-before-bwtest.jar`. Previous env: `/etc/screener/screener.env.bak-20261228`.
- Test scripts and results are in `/root/bwtest`.

**Binance TRADE off since 2026-12-28 07:19 UTC** (owner's decision), spot and futures. No large-trade alerts while MEXC is also off.
- Why: 1 close overnight at 5-7 Mbit/s, then 6 closes on Binance futures at 07:11-07:15 UTC as inbound rose to about 9 Mbit/s.
- Inbound: 8.8 Mbit/s average before (30 s sample), 6.7 after sync (60 s sample, 5 s peaks to 8.5). Depth traffic was also
  about 10% lower in the second sample, so trades account for less than the full 2.1 Mbit/s. No closes in the first 6 minutes.
- Not yet seen at a weekday peak (13:00-17:00 UTC).
- Undo: set `BINANCE_SPOT_TRADE_ENABLED` and `BINANCE_FUTURES_TRADE_ENABLED` to `true` and restart. Previous env:
  `/etc/screener/screener.env.bak-20261228-before-trade-off`.

### Track 2: machine8gb (checked 2026-12-28, read-only)

Steps 1-4 are done. Step 5 (a connection test from France) has not been run: it needs the client's OK.

**Verdict: don't move the Screener here (option 2).** Memory is free, but CPU is not, and the exchanges are far away.

**Capacity** (CPU history covers 19-27 December)

| | Value |
|---|---|
| Machine | 4 vCPU AMD EPYC, 8GB RAM, 96GB disk, Ubuntu 24.04, up 55 days |
| Location | Consistent with France: CloudFront serves it from Paris |
| CPU | 59-64% busy on daily average, day and night; busiest 10 minutes 74% |
| CPU left | About 1.5 cores on average, about 1 core at the busiest |
| CPU steal | 0 reported |
| Memory | About 3GB used, 5GB available, swap barely used, no OOM kills in 30 days |
| Disk | 64% used; 49GB is recorded data, capped at 7 days |
| Network in | 2.2-2.8 MB/s on daily average |

**What uses it.** One Python service, `crypto-mcp` (`/opt/crypto-mcp`): a recorder plus an MCP server.
- It has 1 main process and 5 order-book processes, and uses nearly all the busy CPU.
- Caddy (HTTPS for the MCP server) and Xray (a proxy, public port 8443) also run, with little load.

**What it collects.** From the code defaults; `.env` was not opened and may override them.
- 10 futures exchanges (Binance, Bybit, MEXC, OKX, Bitget, Gate, KuCoin, Kraken, Hyperliquid, Aster), plus spot,
  Binance Alpha, Upbit and Bithumb.
- Trades for almost every coin that has futures; live order books for the top 30 coins plus manually added ones.
- Open interest, funding, liquidations and large-order ("wall") history, in one SQLite file per day.
- Claude reads this through 17 MCP tools. The service also has code for Telegram alerts.

**Can a Screener API replace it?** Not now. The streams overlap only on Binance, Bybit and MEXC. We lack the other
exchanges, open interest, funding, liquidations and stored history. An API could only feed part of it.

**Points for the hosting choice**
- Round trip to the Tokyo-hosted exchange servers is about 240-300 ms, measured on the service's open connections.
  Binance's stream servers are among those hosted in Tokyo.
- The service sometimes reads its sockets too slowly: receive buffers overflowed 102 times in a 50 s sample. One core
  handles most network interrupts. Adding the Screener's streams would make this worse.
- Its Binance spot trade connections appear to last 9-13 hours (rough estimate from bytes received). Its order-book
  connections were all only minutes old, probably because the code reconnects when the top-30 list changes. So this
  is not evidence about Binance disconnects.
- The service restarted on 25 December together with several system services, probably from automatic updates.
- Our login is root, so "read-only" is only a convention. Sharing this machine would also put user data and payment
  secrets next to a public proxy and an AI-facing service.

**Effect on the options:** 2 is ruled out on current load. 3 needs clearly more than 4 cores: this service alone uses about
2.4. 1, 4 and 5 stay open and depend on Track 1.
