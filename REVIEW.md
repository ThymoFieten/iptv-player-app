# What the review looks for

Style, lint, tests, installing and updating are checked by code (`.github/workflows/`). Look for what those miss.
What passes goes to the phones of everyone who uses this app, by itself, and cannot be taken back.

Ask first: does the change do what it says it is for, also in the cases its author did not think of?

## Blocks

Only what you are nearly certain of, after reading the code around it. Say what goes wrong, for whom, and in which situation, and point to the line that shows it. A guess from a name is not enough.

- It does not do what it is for, or breaks something that worked.
- Someone's login, favourites, history or downloads get lost, or stored data from an older version is no longer read.
- `Updater.kt`, the manifest or the workflows change so that phones could stop updating, or a check no longer checks.
- A crash, network or file work on the main thread, a race between threads or coroutines, or a leak of a player, socket or job.
- An error that is swallowed so that the user waits forever or sees nothing.
- A login, stream address or name of what someone watched ends up in a log, a report, this public repository, or on the network where it did not go before.
- It only works for one provider, phone or Chromecast. Lists may miss fields, be huge (250,000 titles) or be broken. Accounts often allow one stream.
- A bug fix without a test that fails without the fix, if a test on the computer is possible. A new test that would also pass if the code were broken.
- It also does something that its description leaves out, sends data to a new address, or weakens a check, the baseline or this file without saying why.

## Worth saying, does not block

At most five, the most useful first: code that is more complex than the problem needs now, a design that will make the next change harder, documentation that is no longer true.

## Leave out

- Anything the other checks enforce, and taste: naming, formatting, small rewrites, extra logging, tiny speed gains.
- What is only possible in theory, or needs circumstances that will not occur. Extra protection where the present one is enough.
- Code that the change does not touch, unless the change breaks it.
- Praise. When there is nothing to say, say that in one sentence.

A change does not have to be perfect. It has to leave the app better than it was. On a second review, only bring up what is still open or new.
Write for the author, in one or two sentences each.
