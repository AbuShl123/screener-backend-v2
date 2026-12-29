# Move the Screener to the new server

Status: in progress. The new server has served all users since 2026-12-29 10:50 UTC; the old one only forwards to it.
DNS points to the new server.
Next: read the peak results (item 11) after 17:00 UTC, then finish the checks in item 16. Last updated 2026-12-29.

## Context

The current server's inbound link is capped at 10 Mbit/s, which is too little for all 3 exchanges and causes the Binance
disconnects (`binance-disconnects-and-hosting-plan.md`, §8). The client bought a bigger server for the Screener.
machine8gb stays as it is.

| | Current server | New server |
|---|---|---|
| Login | `ssh screener` | `ssh screener12gb` |
| Provider | - | Contabo (`vmi3882138`) |
| Address | 185.39.31.120, port 3333 | 204.57.37.210, port 22 |
| Location | Japan | Japan |
| CPU / RAM / disk | 2 cores / 2 GB / 19 GB | 6 cores / 12 GB / 200 GB |
| Link | 10 Mbit/s inbound | 300 Mbit/s (measured: about 290) |

**Rules**
- The current server stays live until the new one has passed the full test in Step 4. The owner chose to switch on 2026-12-29
  before the peak-hours part of that test.
- Passwords and secrets stay out of chat and out of this file.
- Password login stays on for now and does not block the other steps. It is turned off only after all three are proven on
  the new server: the owner's key logs in, the client's key logs in from the client's own computer, and the web console
  (VNC) reaches a root login.

## Step 1. SSH key for the owner

1. **Done 2026-12-28.** The `screener12gb` alias is set up and the owner's key (`~/.ssh/id_ed25519`) is installed.
2. **Done 2026-12-28.** `ssh screener12gb` logs in with the key, without a password. The server's fingerprint is
   `SHA256:e2IDLADAr1VXfeO3+rypa3KcWWQWx7ZdfjJZicjnVe8`.

Later, when there is time, and before the switch in Step 5 if possible:

3. Prepare for turning off password login:
   - **Owner:** check that the web console works. On Contabo this is VNC: connect to the address shown under "VNC" on the
     instance page with a VNC viewer app, then log in as root. It is the way back in if SSH fails.
   - **Client:** run `ssh-keygen -t ed25519` on their own computer and send the owner only the `.pub` file. Claude adds it to
     `authorized_keys`, and the client confirms that they can log in without the server password.
4. **Claude:** once the owner confirms all three checks in the password-login rule above, turn off password login and keep
   root login by key only. Prove both from a second session before closing the first.
   - Put both settings in a new file, `/etc/ssh/sshd_config.d/00-hardening.conf`. The first value read wins, and Contabo's
     `50-cloud-init.conf` turns passwords on. Contabo's boot script also edits `PermitRootLogin` in the main `sshd_config`.
   - Check the login again after a reboot.

## Step 2. Check the machine (read-only)

5. **Done 2026-12-28.** 6 AMD EPYC cores, 12 GB RAM (11 GiB usable), 193 GB disk (2.2 GB used), Ubuntu 24.04.5. Contabo's
   panel shows region JPN. It is a clean install: only SSH is reachable from outside, and there is no swap yet.
6. **Done 2026-12-28**, about 14:01-14:07 UTC on a Monday.
   - **Download: pass.** 224-304 Mbit/s over 60 seconds, about 290 on average. We need well above 20.
   - **Latency: pass.** Median TCP connect to each exchange's nearest endpoint is 1-9 ms (0.5-2 ms on the current server).
     Opening a TLS connection takes 42-63 ms (22-25 ms on the current server).
   - **CPU: usable, but watch it.** Reported steal is 0%, but that number can't be trusted here. With all 6 cores busy for
     25 seconds, a task that normally takes 11 ms took over 24-30 ms in 1% of runs and 226 ms at worst. The likely cause is
     other customers on the same host.

## Step 3. Prepare it

7. **Done 2026-12-28.** Installed Java 21.0.13, PostgreSQL 16.16, Nginx 1.24 and Certbot 2.9, plus 4 GB of swap. The server
   was rebooted into its new kernel, and its clock and PostgreSQL are set to UTC, like the current server.
   - **Firewall:** on, open only for 22 (SSH), 80 and 443. It was enabled with an automatic 3-minute rollback, which was
     cancelled after a new SSH login worked. From outside, 5432 and 8080 are closed.
   - **Before any later firewall change:** SSH is on port **22** here, not 3333. Use the same rollback:
     `systemd-run --on-active=180 --unit=ufw-rollback /usr/sbin/ufw --force disable`, then log in from a second session, then
     `systemctl stop ufw-rollback.timer`.
8. **Done 2026-12-28.** Copied the deployed jar, `trade-thresholds.yml`, env file, frontend, Nginx site and HTTPS certificate;
   checksums match. The systemd unit is the same except for a 4 GB heap.
   - The deployed jar is not the one in the local `target/` folder. Copy it from the server, don't rebuild it.
   - The site answers over HTTPS on the new IP with a valid certificate.
   - The new server can connect to Brevo (port 2525), Multicard and all 3 exchanges.
9. **Done 2026-12-28.** Copied the database. All 12 tables match the current server by content, and the app's database login
   works.
   - Nightly backup at 03:15 UTC to `/var/backups/screener`, kept 14 days (`/usr/local/sbin/screener-db-backup`). Tested once
     by hand.
   - A dump of the live database is on the owner's PC: `~/screener-backups/screener_db-2026-12-28.dump`. The current server
     itself still has no backups.

Good to know about this server:
- `cloud-init.service` shows as failed after a reboot. This is harmless: Contabo's boot script signals `sshd` before it runs.
- Contabo installed hourly jobs that clear the disk cache and trim the disk (`/etc/cron.hourly/free` and `fstrim`, at minute 17
  by default). If the Step 4 test shows hourly stalls, look there first.

## Step 4. Test while the current server serves users

10. **Done 2026-12-28.** The backend started at 15:09:32 UTC with all 3 exchanges on, spot and futures, including all trade and
    kline streams. It also starts at boot. The env file from before this change is
    `/etc/screener/screener.env.bak-20261228`.
    - **First minutes: working.** All 2,638 books synced within 5 minutes, with no disconnects. Traffic is 13-14 Mbit/s, which
      is already more than the current server's 10 Mbit/s link. CPU is about 30%.
    - **Watch: CPU stalls.** Measured on both servers at once for 50 seconds, a 10 ms sleep ended up to 124 ms late on the new
      server (18 ms at p99) and at most 5 ms late on the current one, which carries less load. The feed's 100 ms cycle once
      took 179 ms during startup. Java's own GC pauses are under 0.4 ms, so they are not the cause.
    - **After 18 hours (2026-12-29 09:05 UTC), before the Tuesday peak and with no users connected:**
      - Binance: 1 disconnect in total. Bybit: 20 (6 on the current server in the same hours). MEXC futures: 1.
      - MEXC spot: 112 disconnects, all in bursts between 18:10 and 21:43 UTC, none since. They reconnect by themselves. The
        other exchanges and the traffic stayed normal, which points to MEXC or the route to it, but this is not proven. MEXC
        spot has never run on the current server, so there is nothing to compare with.
      - CPU 27%, traffic 11-12 Mbit/s (busiest minute 23), memory steady, no restarts or errors, no queue overflow.
      - CPU stalls continue: the worst delay in a typical minute is about 140 ms, less at 03:00-05:00 UTC (60-80 ms). The feed's
        100 ms cycle ran slow 110 times, 315 ms at worst. On the current server it never took more than 4 ms.
    - **Cause of the stalls: outside our server.** On 2026-12-29 at 09:13 UTC, a program that only read the clock ran on one core
      for 40 seconds. The core froze 86 times (over 3 ms each, 40 ms at worst, 1.8% of the time), with no other program or
      interrupt running on it. The same test on the current server found no freezes. Cores freeze separately, not together.
      Busy neighbours fit best; a CPU limit or other work on Contabo's host is possible. Contabo's host does not pass on the
      steal counter, so 0% steal means "not reported". The CPU shows only as a generic "AMD EPYC Processor (with IBPB)".
11. Run for 24 hours on a weekday, including the 13:00-17:00 UTC peak. Pass: no recurring disconnects, books synced, CPU
    and link with room to spare. Repeat the item 6 CPU timing check at peak, because reported steal hides stalls.
    - A recorder writes one row per minute to `/var/log/screener-test/probe.csv`: CPU, network, memory, and how late short
      sleeps and a fixed small task finish (the stall check). It stops by itself on 2026-12-29 at about 18:15 UTC.
    - Also read the pipeline health lines in `journalctl -u screener` and the GC logs in `/var/log/screener`.
12. **Done 2026-12-29** by the owner: login, all exchanges, registration and the verification email worked.
    Test login, the live feed and a verification email, using a local hosts-file entry for the domain
    (`204.57.37.210 tc-screener.com www.tc-screener.com`). Opening the bare IP does not test the new server: the frontend is
    built to call `https://tc-screener.com`, which is still the current server.

## Step 5. Switch (short interruption, quiet hours)

13. **Done 2026-12-29 10:49 UTC.** All 12 tables matched before the new backend started; all books synced by 10:54. The database
    it replaced (with the owner's test account) is kept as `screener_db_pre_switch`. The final dump is
    `/root/migration/final.dump` on the old server, whose backend is stopped and disabled.
    Stop both backends. Replace the new server's database with a final copy (it holds the Step 3 copy plus test data), then
    start the new backend. Wait for the books to sync.
14. **Done 2026-12-29 10:50 UTC.** Make the old Nginx forward to the new server, so users with old DNS still reach the right
    database.
    - Old server: `sites-available/screener-forward` is enabled; the original site is still in `sites-available/screener`.
    - New server: `/etc/nginx/conf.d/old-server-realip.conf` trusts the client IP sent by the old server. Without it, forwarded
      Multicard callbacks would fail the IP allow-list. Remove it when the old server is retired.
15. **Done 2026-12-29** by the owner; public DNS returned the new address at 11:04 UTC.
    Change the `@` and `www` A records in Porkbun (TTL is 10 minutes). Users stay logged in, because the JWT
    secret is unchanged.
16. Check the site, feed, email and certificate renewal.
17. Keep the old server for a week. To roll back: stop the new backend, copy the database back, enable and start the old
    backend, point the old Nginx back at `sites-available/screener`, then restore the A records.

## Step 6. Clean up

18. **Committed 2026-12-29** as `093badb` on `feature/abu-asterdex-exchange`. Still to do: merge it into `main`.
19. **Done 2026-12-29.** Update `deployment-guide.md` for the new server.
20. Harden or cancel the old server. It still accepts root passwords.

## Open questions

- Does Multicard restrict access by server IP? It accepts connections from the new server, but logging in to it is untested.
  Brevo works (item 12).
