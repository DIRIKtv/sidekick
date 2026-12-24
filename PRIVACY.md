# Privacy

Sidekick has no servers, accounts, ads or analytics of its own. This is everything it stores and sends.

## Stored on your TV
- **Your Kick sign-in** (if you sign in): a session token, encrypted with a key kept in the Android
  Keystore. Signing out deletes it.
- **Settings, favorites and watch history** (what you watched and where you stopped in past
  broadcasts). Clear the history under Settings → Clear watch history.
- **The last crash**, if there was one, so you can choose to report it.
- None of this is backed up to the cloud by the app or sent anywhere else, apart from problem reports
  if you turn them on, and the last crash if you include it in a bug report (see below).

## Network connections
| Service | Why | What it receives |
| --- | --- | --- |
| **kick.com** | Streams, chat, channels, clips; your follows if signed in | Your sign-in token, only for account features (follows, follow/unfollow) |
| **7tv.io / cdn.7tv.app** | 7TV chat emotes (can be turned off) | Which channel's emotes to load |
| **github.com** | Checking for and downloading updates (can be turned off) | Nothing beyond a normal download |
| **The DNS server you pick** | Finding the servers above, if you choose one under Settings → Playback → DNS server | The names of the servers Sidekick connects to |
| **Sentry** (sentry.io) | Problem reports, only if you turn them on; feedback, only when you press Send | The technical details and the message described below |

By default Sidekick uses your TV's own DNS and contacts none of the DNS providers it lists. If you
choose Cloudflare, Google, Quad9, OpenDNS or AdGuard, the names of the servers Sidekick connects to
(such as kick.com) are sent to that provider, encrypted. When the provider has no answer or can't be
reached, your TV's own DNS is used instead. The Kick sign-in page and problem reports always use your
TV's own DNS.

As with any app, these services can see your IP address when Sidekick connects to them.

## Problem reports (off unless you turn them on)
Sidekick can tell its developer when it crashes or when streams won't play. **This is off by default.**
You can turn it on in Settings → Feedback → Send problem reports, and after a crash Sidekick offers it once.
Until you do, the reporting code isn't started and connects to nothing.

Reports go to [Sentry](https://sentry.io), a crash-reporting service that stores them for Sidekick's
developer. Every report has the app version, your TV's make and model, its Android version, the time,
and random ids for the report and that run of the app. On top of that:

- **A crash or freeze** adds where in Sidekick's code it happened and the error's message. Web addresses,
  sign-in tokens, IP addresses, file paths and quoted text are removed from the message on your TV
  before it's sent.
- **Playback that fails for good, or a live stream that keeps stalling,** adds whether it was live or a
  recording, the picture quality, the video codec, whether low latency is on, how much video was
  buffered, the estimated connection speed and the error code. At most three of each are sent each
  time the app runs.

Sidekick never puts your Kick sign-in or account name, the channels you watch, stream addresses, your
searches, chat, watch history or anything about your home network in a report. The error's message is
the one part it doesn't write itself, which is why it's cleaned as described above. Nothing in a
report ties it to other reports from the same TV on other days, and Sidekick sends a blank IP address
so that Sentry doesn't use yours to work out where you are.

To stop, turn off **Send problem reports** in the same place. Nothing more is sent from then on, and
reports still waiting on your TV are deleted. The setting isn't part of a backup, so restoring one on
another TV never turns it on there. Copies of Sidekick built without a reporting address (most builds
other than the official releases) don't have this feature at all.

## Feedback you write
**Report a bug** and **Suggest a feature** in Settings → Feedback send a message you write to Sidekick's
developer, also through Sentry. Nothing is sent until you press **Send**, and pressing it sends that one
message only. It doesn't turn on problem reports. A message has:

- what you wrote, and whether it's a bug report or a suggestion
- Sidekick's version, your TV's make and model, and its Android version
- your email address, only if you fill it in, to reply to you
- the last crash, only for a bug report and only if you include it: when it was, which error, and where in
  Sidekick's code, cleaned in the same way as in problem reports. You can read it before sending.

Like any message it also has the time and a random id, and it's sent with a blank IP address. Sidekick
doesn't add your Kick account, the channels you watch, your settings or your history. What you type isn't
changed, so leave out anything you'd rather keep to yourself. Messages are kept by Sentry for Sidekick's
developer to read. Sentry also runs them through an AI model to filter out spam and give them a title. To
have one deleted, [open an issue](https://github.com/DIRIKtv/sidekick/issues) saying roughly when you sent
it, without repeating what was in it.

If you write on your phone, Sidekick runs a small web page on your **home network** while the QR code is on
screen, which only accepts requests with the random one-time key in that code. What you write travels from
your phone to the TV **without encryption** (plain HTTP), and from the TV to Sentry encrypted. Text you
haven't sent is kept in the TV's memory until Sidekick closes.

If you use GitHub instead, nothing goes through Sentry. Your phone opens GitHub with your text and the
details above filled in (never your email address), and what you submit there is public. Copies of Sidekick
built without a reporting address only offer GitHub.

## Signing in with your phone
While the sign-in screen is open, Sidekick runs a small web page on your **home network** that your
phone opens from the QR code. It only accepts requests carrying the random one-time key in that QR,
and stops when you leave the sign-in screen.

The email and password you type on your phone travel to the TV **over your local network without
encryption** (plain HTTP, since it never leaves your home network). The TV enters them into Kick's own
sign-in page and keeps them in memory only for that, never saving them. Only use phone sign-in on a
network you trust; otherwise sign in with the remote's on-screen pointer instead.

## Optional TV features
On Android TV / Google TV, Sidekick adds a "Live on Kick" row and Play Next entries to the system home
screen. These live in Android's TV database on the device and are removed if you uninstall the app.

## Contact
Questions or concerns: [open an issue](https://github.com/DIRIKtv/sidekick/issues).
