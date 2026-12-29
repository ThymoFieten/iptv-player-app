# What the review looks for

Style, lint, tests, installing and updating are checked by code (`.github/workflows/`). Look for what those miss.
What passes goes to the phones of everyone who uses this app, by itself, and cannot be taken back.

A problem **blocks** when you can say what goes wrong for whom, after reading the code around it:

- Someone's login, favourites, history or downloads get lost, or stored data from an older version is no longer read.
- `Updater.kt`, the manifest or the workflows change so that phones could stop updating, or a check no longer checks.
- Network or file work on the main thread, a crash, or a leak of a player, socket or job.
- A login, stream address or name of what someone watched ends up in a log, a report or on the network where it did not go before.
- It only works for one provider, phone or Chromecast. Lists may miss fields, be huge (250,000 titles) or be broken. Accounts often allow one stream.
- A bug fix without a test that fails without the fix, if a test on the computer is possible.
- The change does something else than its title says, sends data to a new address, or weakens a check, the baseline or this file without saying why.

Everything else worth saying does not block. Leave out taste, praise and what is only possible in theory. Write for the author, in one or two sentences each.
