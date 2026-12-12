# GramalyzerBot

The shared Java 25 / Spring Boot backend behind the Gramalyzer admin website ([GramalyzerVibe](https://github.com/Halty323/GramalyzerVibe)) and the Telegram bot. It has two modules that share one database and one Telegram bot:

| Module | Package | What it does |
|---|---|---|
| **CRM workspace** | `workspace` | The website's internal REST API (`/api`): channels, the post queue (text, pictures, albums, video, GIFs, link buttons), the delivery worker, observed subscriber history, demo data. |
| **Channel analytics** | `analytics`, `bot`, `channel`, `post`, `user`, `settings`, `scheduler` | The Telegram bot: works out **when to post** and **what to write about**, configured entirely in Telegram DMs, with Owner / Admin / Moderator roles, invites, weekly digests and "good time to post" nudges. |
| **Bridge** | `crm` | Keeps the two in step and serves the analysis and the channel viewer's feed to the website (`GET /api/channels/{id}/insights`, `/feed`). |
| **Public channel tracking** | `tracking` | Watchlists of public channels nobody had to add the bot to, for both the website and the bot: subscribers, average views, engagement rate, posting rhythm, top posts and subscriber history, read from Telegram's public web preview. |
| **Languages** | `i18n` | The bot speaks English, Russian, Ukrainian, Hindi, Indonesian, Portuguese, Spanish, Arabic, Persian, Uzbek, Turkish and Vietnamese. |

**Gramalyzer Studio**, a native desktop client for Windows, macOS and Linux written in Rust, lives in [`desktop/`](desktop/README.md). It uses the same API and token as the website and adds AI writing tools.

## Run it

With the UI from the sibling GramalyzerVibe checkout:

```sh
cd ../GramalyzerVibe
npm run dev      # demo profile: sample data, Telegram off
npm test
```

Or with a local JDK 21 and Maven:

```sh
mvn test
mvn spring-boot:run -Dspring-boot.run.profiles=demo
```

The demo profile never starts Telegram polling or sends posts. It uses a separate H2 database under `.data/demo`. Its sample channels (`design`, `tech`, `makers`) get sample analytics the first time the website asks for their insights.

### Docker

Everything runs on your own machine as two containers. Check out GramalyzerVibe next to this repository, as for local development. Then:

```sh
docker compose up -d --build                  # both containers
#   gramalyzer: backend + Telegram bot + website  → http://localhost:8080
#   studio:     Gramalyzer Studio in the browser   → http://localhost:6080

docker compose up -d --build gramalyzer       # only the bot and the website
docker compose up -d --build studio           # only Studio
docker compose exec gramalyzer cat /app/keys/api-token   # the token to sign in to the website with
docker compose logs -f gramalyzer             # first start with a bot: look for "/claim CODE" if BOT_ADMINS is empty
```

Nothing has to be configured. On its first start the `gramalyzer` container makes a workspace token and keeps it in the `gramalyzer-keys` volume; Studio reads it from there and signs in by itself. To switch the bot on, `cp .env.example .env` and set `TELEGRAM_BOT_TOKEN` (and `BOT_ADMINS`). A token in `.env` replaces the generated one.

**Every channel is refreshed when things open or close.** Each pass reads every managed channel (member counts of the bot's and the website's channels, view marks of own posts) and every watched public channel (posts, views, subscribers), stalest first. It runs:

* when the `gramalyzer` container starts, and when it stops: `docker stop` sends SIGTERM, the server refreshes for up to `REFRESH_STOP_BUDGET` (25 s), backs up the database, then shuts down. Channels it doesn't reach are read first on the next start;
* when the website or the mobile app is opened or closed, and when Studio is opened or closed (the Studio container also asks on `docker stop`). These go through `POST /api/refresh`, which skips channels read in the last 2 minutes and runs at most once a minute, so reopening an app never hammers `t.me`.

**Failsafe by design:**

* *Restarts:* both containers have health checks and `restart: unless-stopped`, so a crash, an out-of-memory JVM (`ExitOnOutOfMemoryError`) or a reboot of the machine brings them back. `init: true` forwards Docker's stop signal, and `stop_grace_period` leaves room for the last refresh.
* *Data:* the built-in H2 database lives in the `gramalyzer-data` volume. It is copied to `gramalyzer-backups` once a day and on every shutdown (the newest `BACKUP_KEEP`, default 7, are kept). To restore one: `docker compose stop gramalyzer`, unzip the backup into the data volume, start it again.
* *Sign-ins* are signed cookies, so the website stays signed in when the server restarts. Changing the token signs everyone out.
* *Reconnecting:* the website, the app and Studio keep retrying while the server is down and pick up where they were; Studio waits for the token if it starts first.
* *One bad channel* (deleted, private, `t.me` unreachable) keeps its last good data and never stops the others.
* *Only this machine* can reach ports 8080 and 6080 (bound to `127.0.0.1`). If anything else can reach 6080, set `STUDIO_VNC_PASSWORD`. Logs rotate (5 × 10 MB per container).

Other setups:

* **Demo** with sample data, Telegram off: `docker compose -f compose.demo.yaml up --build` → http://localhost:8080. Its H2 files live in `demo-data`.
* **PostgreSQL** instead of the built-in database: `docker compose -f compose.yaml -f compose.postgres.yaml up -d --build` (set `POSTGRES_PASSWORD`). Back it up with `pg_dump`.
* **A public server with HTTPS** (Caddy): see [deploy/VPS.md](deploy/VPS.md). Spring honours `X-Forwarded-*` headers, so the session cookie is marked `Secure` behind HTTPS.
* **Studio as a native window** instead of a container: the binaries in [desktop/README.md](desktop/README.md). They refresh on open and close in the same way.
* **Updates:** `git pull` in both checkouts, then `docker compose up -d --build`. Flyway migrates the database on start, after a backup was taken on the way down.
* **Tests:** the image build skips them (`-DskipTests`); run `mvn test` or CI before deploying.

### Configuration files

Built-in defaults live in `src/main/resources/gramalyzer-defaults.properties`, and every value there can be set through an environment variable. For your own settings, create `src/main/resources/application.yml`; it is git-ignored and overrides any default.

It is also left out of Docker images, so containers are configured only through `.env` and environment variables. Precedence, lowest first:

1. defaults
2. your `application.yml`, then `application-demo.yml` when the demo profile is active
3. environment variables
4. command-line arguments

### Live configuration (environment variables)

| Variable | Required | Meaning |
|---|---|---|
| `GRAMALYZER_API_TOKEN` | yes, outside demo | Token the website signs in with |
| `TELEGRAM_BOT_ENABLED` | – | `true` starts long polling, the posting worker and the analytics jobs |
| `TELEGRAM_BOT_TOKEN` | when enabled | From @BotFather. **Never commit it.** |
| `BOT_ADMINS` | – | Who may open `/admin` in the bot: comma-separated `@usernames` and/or numeric user ids, e.g. `@halty,123456789`. A username takes effect when that person next messages the bot. If empty, the log prints a one-time `/claim CODE` at startup. (`BOT_ADMIN_IDS` still works as the old name.) |
| `BOT_PUBLIC_REGISTRATION` | – | `true` (default): anyone may connect a channel; can be switched later in `/admin` |
| `BOT_DEFAULT_TIMEZONE` | – | Timezone for newly connected channels until someone sets one (default `UTC`) |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | – | PostgreSQL in production. The default is a local H2 file. |
| `VIEWS_READER_URL` | – | The views reader (see "Views for every channel"); compose sets `http://views:8081`. Empty: views from public pages only |
| `VIEWS_READER_SECRET` | – | Optional shared secret, sent as `X-Reader-Secret`; set the same `READER_SECRET` on the reader |
| `VIEWS_CHECK_EVERY` / `VIEWS_REFRESH_EVERY` / `VIEWS_FULL_EVERY` | – | How often views are read: posts at their 1/6/24 h marks (default `PT10M`), the last 30 days (`PT1H`), every post (`P1D`) |
| `TRACKING_REFRESH_ENABLED` | – | `true` (default): refresh watched public channels in the background. Switch it off where `t.me` can't be reached. |
| `TRACKING_REFRESH_EVERY` | – | How often each watched public channel is fetched again (default `PT2H`). Every visit adds that day to its subscriber history. |
| `REFRESH_ON_START` / `REFRESH_ON_STOP` | – | `true` (default): refresh every managed and watched channel when the server starts / before it stops |
| `REFRESH_STOP_BUDGET` | – | How long the last refresh before shutdown may take (default `PT25S`); keep Docker's `stop_grace_period` above it plus 15 s |
| `REFRESH_COOLDOWN` | – | Minimum gap between refreshes the apps ask for (default `PT1M`) |
| `BACKUP_ENABLED` / `BACKUP_DIR` / `BACKUP_KEEP` | – | Daily and shutdown zip copies of the built-in H2 database (default on, `./.data/backups`, keep 7). Ignored with PostgreSQL. |
| `TRACKING_MAX_PER_PERSON` / `TRACKING_MAX_WEB` | – | Watchlist sizes: per person in the bot (default 20; only while paid plans are off) and for the website (default 100) |
| `BILLING_ENABLED` | – | Paid plans in the bot (see below). Off by default for local runs and the demo; `compose.vps.yaml` turns it on |
| `BILLING_CREATOR_STARS` / `BILLING_PRO_STARS` | – | Monthly prices in Telegram Stars (defaults 250 and 750). New subscriptions use the new price; running ones keep theirs |

Then add the bot to your channel as an admin. To let the website's queue publish, give the bot **Post messages**. For comment counts, also add it to the linked discussion group. Open the bot in a private chat and tap **Connect my channel**, or just add it: the person who adds it becomes the channel's Owner in the bot.

## How the two modules fit together

* **One Telegram bot.** `bot.TelegramBot` is the only update consumer. Every update goes first to `CrmBridge.observe`, which handles channel discovery and channel posts for the website. Then `UpdateRouter` runs the analytics bot. `bot.BotRegistration` starts polling with an explicit `allowed_updates` list. The Spring starter's default polls with an empty list, which never delivers `message_reaction_count`, the update the analytics depend on.
* **One channel, two rows.** The website's `workspace_channels` (string ids) and the bot's `channels` describe the same Telegram chat. They are matched by chat id and linked through `channels.workspace_channel_id`. Linking happens when the bot is added, when someone connects through the bot, or on the first insights request. A channel connected only through the bot is also registered in the CRM.
* **Shared timezone.** Changing it on the website updates the bot. Picking one in the bot updates the website. The other settings belong to one side each: the queue's pause, signature and notifications to the website; the analysis window, metric, digest and nudges to the bot.
* **Posts the website publishes are analysed too.** Telegram doesn't send a bot updates about its own channel messages. So after each delivery, `PostingWorker` publishes a `WorkspaceEvents.PostPublished` event, and the bridge adds the post to the analysis.
* **Separate subscriber histories.** The website keeps its daily `channel_daily_metrics`. The bot keeps finer-grained `subscriber_snapshots` for its growth view.
* The workspace package never imports analytics code. It only publishes Spring events (`WorkspaceEvents`).

## Internal API

All under `/api`, with the same auth as before (session cookie from `POST /api/login`, or `Authorization: Bearer $GRAMALYZER_API_TOKEN`; no auth in demo). Errors are `{"error": "..."}`.

| Method | Path | |
|---|---|---|
| GET | `/api/health` | unchanged |
| POST | `/api/login` | unchanged |
| GET | `/api/workspace` | unchanged |
| PATCH | `/api/channels/{id}` | unchanged. A `timezone` change now also reaches the bot. |
| POST / PATCH / DELETE | `/api/posts[/{id}]` | posts can now carry `media` (up to 10 uploads from `/api/media`), `buttons` (`[{text, url}]`, up to 8), `silent` and `pin`. Left out on PATCH, they keep their values. |
| GET | `/api/channels/{id}/insights` | the analysis for one channel (`ChannelInsights` in `shared/types.ts`) |
| **GET** | **`/api/channels/{id}/feed?tz=`** | **new:** the channel's messages for the viewer (`ChannelFeed`). `source` says where they came from: `preview` (the public web preview, with views and reactions), `bot` (what the bot collected) or `workspace` (the website's own posts). Scheduled posts are always included. |
| GET | `/api/channels/{id}/photo` | the channel's Telegram profile photo (JPEG), fetched by the bot so its token stays on the server. 404 when the channel has none or the bot hasn't seen it. Cached for an hour, with an `ETag`. |
| **GET** | **`/api/tracked?tz=`** | **new:** the website's watchlist (`TrackedSummary[]`) |
| **POST** | **`/api/tracked`** | **new:** `{"username": "@durov"}` (also `t.me/…` links) adds a public channel and returns it (`TrackedDetail`, 201) |
| **GET** | **`/api/tracked/{username}?tz=`** | **new:** any public channel, watched or not: info, stats, top posts and the latest ~60 posts (`TrackedDetail`) |
| **POST** | **`/api/tracked/{username}/refresh`** | **new:** fetch it again now |
| **DELETE** | **`/api/tracked/{username}`** | **new:** remove it from the watchlist (204) |
| **POST** | **`/api/refresh?reason=`** | **new:** refresh every managed and watched channel in the background (202). The website, the app and Studio call it when they open and close. Skipped when a pass ran in the last minute. |
| **GET** | **`/api/refresh`** | **new:** `{running, current, last}`: how the last pass went (`channels`, `refreshed`, `failed`, `left` for next time) |
| **GET** | **`/api/channels/{id}/growth?days=30`** | **new:** joins and leaves of an own channel per day, the posts that brought or lost the most people, and promo links (`ChannelGrowth`) |
| **POST** | **`/api/channels/{id}/promo-links`** | **new:** `{"name": "Shoutout in @friend", "cost": 20, "currency": "$"}` makes an invite link for one promo (needs the bot's "invite users via link" right) |
| **DELETE** | **`/api/channels/{id}/promo-links/{linkId}`** | **new:** revoke a promo link; the people who joined through it stay counted |
| **GET** | **`/api/channels/{id}/cross-promo`** | **new:** the channel's cross-promo profile, partners that fit and swaps with what each side's post brought (`CrossPromo`) |
| **PUT** | **`/api/channels/{id}/cross-promo/profile`** | **new:** `{"topic": "TECH", "language": "en", "pitch": "…", "enabled": true}` |
| **POST** | **`/api/channels/{id}/cross-promo/swaps`** | **new:** `{"partner": 42}` asks a matched channel to swap posts |
| **GET** | **`/api/channels/{id}/views`** | **new:** view speed: the channel's usual views 1, 6 and 24 hours after posting, and each recent post against it (`ViewSpeed`) |
| **GET** | **`/api/channels/{id}/gaps`** | **new:** competitor gaps: formats, hours, lengths and topics that win for the watchlist and not for this channel, and where it's ahead (`CompetitorGaps`) |
| **GET** | **`/api/channels/{id}/search-check`** | **new:** how findable the channel is in Telegram search: a score out of 100, checks, the words its posts are about, title and username ideas (`SearchCheck`) |
| **POST** | **`/api/channels/{id}/draft-score`** | **new:** `{"body": "…", "media": ["photo"], "buttons": 0, "scheduledAt": "…", "postId": null}` rates a draft against what worked on the channel and returns the next 3 free good times (`DraftScore`) |
| **GET** | **`/api/channels/{id}/best-slots?count=5`** | **new:** the next free good times for the queue |
| **POST** | **`/api/channels/{id}/fill-slots`** | **new:** `{"postIds": null, "apply": false}` spreads the channel's drafts over the next free good times; `apply: false` only previews |
| **GET** | **`/api/channels/{id}/evergreen`** | **new:** the channel's best posts from 3+ months ago (`Evergreen`) |
| **POST** | **`/api/channels/{id}/evergreen/{messageId}`** | **new:** queues a silent repost of that post (an album with all its parts) at the next free good time; 409 when there's none or it's already queued |
| **GET** | **`/api/channels/{id}/goal`** | **new:** the subscriber goal with its pace and projection, the weekly posting streak, and two suggested goals when there is none (`ChannelGoal`) |
| **PUT** / **DELETE** | **`/api/channels/{id}/goal`** | **new:** `{"target": 5000, "deadline": "2026-12-31"}` sets the goal (it starts from today's count); DELETE removes it |
| **PUT** | **`/api/channels/{id}/streak`** | **new:** `{"postsPerWeek": 3}` posts a week that keep the streak going (1–21) |
| **POST** | **`/api/channels/{id}/cross-promo/swaps/{swapId}/{accept,decline,cancel,end}`** | **new:** answer, take back or end a swap; accepting makes a promo link in both channels |
| **POST** | **`/api/media?name=`** | **new:** upload a picture, GIF or video for a queued post (raw body with its `Content-Type`; 10 MB for pictures, 50 MB otherwise). Returns `{id, kind, name}` for the post's `media` list. Unused uploads are removed after a day. |
| GET | `/api/media/{id}` | an uploaded file |

`tz` is an IANA zone (`Europe/Kyiv`) for the posting-hours histogram; UTC by default. Tracking errors also carry a `code` (`invalid_username`, `private_link`, `not_found`, `not_channel`, `unreachable`, `limit`, `not_tracked`) that the website translates.

`status` is `ready`, `learning` or `not_connected`:

* `learning`: fewer than 20 usable posts. Only `counts`, `postsNeeded`, `cadence` and `audience` are filled.
* `not_connected`: the bot has no data for this channel yet.

When `ready`, the response also has:

* `bestTimes`, `experiments`, and a 7×24 `heatmap` (Monday first, in the channel's timezone)
* `suggestions`: the next real date-time of each best slot, ready to use as a publishing time
* `content`: lift by format, length, link / no link, hashtag topic, keyword and posts-per-day
* `topPosts` and `audience` (subscriber trend)

"Lift" is a multiplier of the channel's typical engagement.

## Joins, leaves and promo links

An admin bot hears about every subscriber who joins or leaves an own channel (the `chat_member` update, requested in `allowed_updates`). The `growth` package keeps those events, with each person stored only as a one-way hash per channel.

* **Per post.** Each post gets the joins and leaves from its time until the next post (at most 24 h). The bot's 📈 Growth screen, the weekly digest and the website show the posts that brought the most people and those after which people left. Joins through promo links don't count towards posts.
* **Promo links.** `/promo` (or 🔗 on the Growth screen) makes a named invite link per ad or shoutout, e.g. `Shoutout in @techdaily 20$`. Telegram reports the link with each join, so the bot counts who joined through it, who stayed and the cost per subscriber who stayed.
* **Leave waves.** When at least 5 people (and 0.5% of the channel) leave within an hour and far more leave than join, team members with nudges on get one alert, at most every 12 hours.
* Telegram sends nothing from before the bot asked for these updates, so counting starts on deploy. Sample channels get a month of generated joins, leaves and three promo links.

## Views for every channel

The Bot API never reports views, so the `views` package collects them for every own channel from the best source that works (`ViewCollector`), and every statistic uses them: the success metric, best times, draft score, gaps, view speed, growth per post, the website's post list and Overview, the feed and the AI's channel context.

| Source | Channels | What it gives |
|---|---|---|
| `telegram` (the views reader) | any channel the bot is in, **private ones too** | exact views, forwards and comment counts |
| `preview` (`t.me/s/<username>`) | public channels | views (rounded above 1,000), ~20 posts a page |
| `none` | private channels without the reader | nothing: statistics fall back to reactions and comments |

**The views reader** (`views-reader/`, the `views` service in compose.yaml) is a small Python service that signs the bot in to Telegram's full API (MTProto) with its own token and calls `channels.getMessages`, which bots may use and which returns each post's view counter. Set it up once:

1. Open https://my.telegram.org, sign in, open **API development tools** and create an app (any name). Copy the **api_id** and **api_hash**.
2. Put them in `.env` as `TELEGRAM_API_ID` and `TELEGRAM_API_HASH` and run `docker compose up -d --build`.
3. Optional, for channels the bot isn't in: `docker compose run --rm views python login.py` signs your own account in and prints `READER_USER_SESSION` for `.env`. The bot is always asked first; your account only reads what the bot can't, a few requests an hour. The session opens your account like a password: keep `.env` private.

Without the API ID the reader stays idle and says why (`docker compose logs views`); public channels keep working from their page. Outside Docker, run it with `pip install -r views-reader/requirements.txt && python views-reader/reader.py` and set `VIEWS_READER_URL=http://127.0.0.1:8081`.

**When views are read:** every 10 minutes for posts that just passed 1, 6 or 24 hours, every hour for the last 30 days (views keep growing for weeks), once a day for every stored post (weekly from public pages), and whenever a channel's public page is read anyway. Views never go down: a rounded "1.2K" after an exact 1,234 keeps 1,234.

## View speed

Each own post's views are kept at 1, 6 and 24 hours. A reading counts for a mark only when it is close to it (within a quarter of the mark, at least 30 minutes), and is scaled to the exact hour.

* **Usual pace.** The median of the channel's last 30 posts at each mark, once at least 5 posts have one.
* **Alerts.** A new post under 60% of the usual pace at 1 or 6 hours ("lagging") or over 180% ("flying") sends one alert to team members with the digest on, with tips, the channel's next good slot and a 📌 Pin button (silent pin, needs the bot's pin right).
* **Views metric.** "Views after 24 hours" can be picked as the success metric, so best-time advice ranks by views instead of reactions. Private channels can use it once the views reader is set up.
* `/speed` (or ⚡ on the dashboard) and the website's Insights page show each post's three marks. Sample channels get generated views, with the newest post lagging.

## Competitor gaps

`/gaps` (or 🔍 on the dashboard, or the website's Insights page) compares a channel with the watchlist (`gaps` package). Channels differ in size, so every post is scored against its own channel's median ("lift", 1.0× = a typical post there): competitors by views, the user's channel by views when the public page shows them and by reactions and comments otherwise. Posts under 12 hours old are left out.

* Posts are grouped by format, 4-hour block, length and topic (words and hashtags; words in more than 35% of a channel's posts are its signature and skipped).
* A **gap** is a group that does at least 1.15× for competitors (4+ posts, 3+ for topics) that the user rarely posts (under half their share) or that works clearly worse for them. Groups made of mostly the same posts count once, so "video" and "tutorial" aren't two findings when every tutorial is a video. Each gap shows the competitors' best post as an example.
* **Where you're ahead** lists groups that do 1.15× or more for the user and clearly less for competitors.
* It needs 15 competitor posts and 8 of the user's. A sample channel that watches only sample channels is compared with three sample competitors built in memory. The website's "Explain with AI" turns the gaps into a plan with the user's own AI provider.

## Search check

`/seo` (or 🔎 on the dashboard, or Insights) scores how findable a channel is in Telegram search out of 100 (`seo` package). Telegram matches the title and username, so those carry most of the points: public at all (15), title length (10), title or username has the channel's main word (25), no emoji or symbol clutter (10), a readable username (10) that matches the title or topic (10), a description (10) that uses the channel's words (10).

Nobody outside Telegram knows search counts, so the channel's words come from its own posts: words in at least 3 posts and hashtags in 2, minus signatures and words every channel uses. It suggests titles with the main word added and Latin usernames made of the title and topic words; the website's "Rewrite with AI" drafts names and a description. The description is read with `getChat` and kept for an hour.

## Draft score and best times

`/score` (or 📝 on the dashboard, or the website's post editor) rates a draft before it goes out (`planner` package). The draft is compared with the channel's analysis on six things, each as a lift (1.0× = a typical post): format, length, link, time slot, hashtags and words. They combine into an expected lift, weighted (format 1, length 0.7, link, hashtags and words 0.5, time 0.5 because one weekday/hour cell rests on few posts, each factor capped at 0.5–2×), and a score out of 100 (50 = typical, 100 = twice that). A factor is flagged when the channel's best option beats it by 0.15× or more, and "could reach" is the expected lift with every flagged factor fixed. It needs 10 posts with reactions. In the bot, send the draft as you'd post it (a picture or video with its caption works too); on the website the score updates as you type, "Use best time" moves the post to the best free slot and "Fix with AI" rewrites the text for the flagged length, link and hashtags with the user's own AI provider.

**Free good times** are the analysis's best weekday/hour cells over the next two weeks, later days counting slightly less, keeping 3 hours from anything queued and no more posts a day than the channel usually publishes (1–3). Channels without enough posts get 9:00, 13:00 and 18:00. The website's Schedule page can spread all drafts over them in one go, the best slot to the oldest draft, after a preview.

**Evergreen reposts** (`/evergreen`, 🔁 on the dashboard, or Schedule on the website) list the channel's posts from 3+ months ago that did 1.3× or more of its median, up to six, best first. A repost is queued silently at the next free good time and sent with `copyMessage` (or `copyMessages` for an album), so pictures and buttons come along without "forwarded from" and without the signature. A post reposted in the last three months isn't offered again; polls are never offered. Sample channels in the bot can't repost.

## Growth goal and posting streak

`/goal` (🎯 on the dashboard, or the website's Overview and Insights) sets a subscriber goal: a number by a date (`goals` package). It starts from the count when it's set. The **pace** is the straight-line change over the last 14 days of subscriber readings (taken every 6 hours), and the projection carries it on to the deadline, so it's a trend, not a forecast. A goal is *on track* when that projection reaches the target, *behind* when it doesn't, and *too early to tell* until there are two readings at least two days apart. Without a goal, two are suggested: what the current pace reaches by the end of this month (rounded down, so it starts on track) and a third more than the pace over about three months. In the bot, `+500`, `5000`, `5k` or `+1.5k 31.12.2026` all work.

The **posting streak** counts weeks in a row (Monday to Sunday in the channel's timezone) with at least the chosen number of posts (3 by default, 1–21). This week counts once it has them, and until then the streak stays alive. The weekly digest shows the goal and the streak. The team gets one message when the goal is reached, and on Saturday from 10:00 the people who get nudges hear when a streak of 2+ weeks will end unless more posts go out that week.

## Cross-promo

Channels that use Gramalyzer can swap posts (🤝 on the Growth screen, `/swap`, or the website's Insights page). A channel opts in with a topic and language (`crosspromo` package). Partners post in the same language, have the same or a related topic, and are at least a fifth of each other's size; the fit score weighs topic (45%), size (35%) and reactions per subscriber (20%). Channels with the same owner and pairs with an open swap aren't suggested.

A request goes to the partner's admins in the bot with Accept and Decline buttons. On accept both channels get a promo link named `Swap: <partner>`, so each side sees how many people the other's post brought and who stayed. The partner's link and owner's @username show only after a yes. A channel can have 5 unanswered requests at a time. Sample channels get eight sample partners (who say yes at once), a running swap and one request to answer.

## Public channel tracking

Anyone can keep an eye on a public channel without being its admin and without adding the bot: on the website (Channel viewer, Watchlist) or in the bot (`/track @username`, `/watchlist`, the 🔭 button, or just pasting a `t.me` link).

* **Where the numbers come from.** Telegram's public web preview (`t.me/s/<username>`) shows anyone a channel's title, description, subscriber count, media counters and its last ~20 posts with view counts and reactions. The first lookup also reads one older page. When the bot is running, `getChat` and `getChatMemberCount` fill in the exact subscriber count. Channels that hide their preview still show their size; posts and views stay empty.
* **History builds up over time.** Each refresh (every 2 hours while somebody watches the channel) updates the posts still on the preview and stores that day's subscribers and average views, so growth charts start from the day a channel is first watched.
* **Shared fetches.** A channel watched from the website and by several people in the bot is fetched once. Channels somebody only looked at are forgotten after 3 days.
* **What's computed:** average views of posts older than 12 h, ER (views ÷ subscribers), reactions per 100 views, posts per day, format mix, hashtags, busiest hours and weekdays, top posts, and 7/30-day subscriber change.
* In the demo profile, three made-up channels are on the website's watchlist so the viewer works without reaching Telegram.

## Paid plans (Telegram Stars)

With `BILLING_ENABLED=true` the bot sells monthly plans. Telegram requires Stars for digital goods inside bots, and no payment provider or BotFather setup is needed.

| Plan | Price | Own channels | Watchlist |
|---|---|---|---|
| Free | – | 1 | 3 |
| Creator | 250 ⭐ / 30 days | 3 | 10 |
| Pro | 750 ⭐ / 30 days | 10 | 25 |

* **Buying.** `/plan` (also the 💎 button under *Channels*) shows the plan, usage and offers. A button creates a Stars subscription invoice (`createInvoiceLink` with a 30-day `subscription_period`); Telegram renews it by itself and sends another successful payment each month. Cancel and resume are buttons on `/plan` (`editUserStarSubscription`). Buying another plan stops the old subscription.
* **What a plan limits.** Channels a person *owns* (demo channels don't count) and their own watchlist. Moderators and admins invited to a channel use its owner's plan. If a plan ends with more channels connected than it covers, the oldest ones keep working; the rest show a "paused" notice instead of insights and get no digests or nudges, while posts are still recorded. Bot admins have no limits.
* **Records.** Every payment is stored in `payments` with Telegram's charge id. A plan runs until `users.plan_until`, plus a day's grace for a late renewal unless renewal was cancelled; nothing has to run on a schedule.
* **Support and refunds.** `/paysupport` (Telegram requires it) lists the person's recent payments; `/paysupport <message>` forwards the message and those payments to the bot admins. Admins refund with `/refund <charge id>`; a refund of the current period ends the plan and stops its renewal. `/admin` shows payments and Stars from the last 30 days.

## Languages

The bot picks the language from the person's choice (🌐 Language, `/language`), then from their Telegram app's language, then English. Texts live in `src/main/resources/i18n/bot_<code>.properties`: Telegram HTML with `{0}` placeholders, plus plural forms per language (`.one`, `.few`, `.many`…). `I18nTest` checks that every language has every key with the same placeholders and HTML. The command menu is published in each language. To add a language, add it to `i18n.Lang` and copy `bot_en.properties`.

## What the analysis can and can't see

* **The Bot API has no view counts.** Views come from the views reader (any channel the bot is in) or a public channel's page; see "Views for every channel". With views known, the success metric is views a day after posting; without them, "engagement" means reactions + 3 × comments (switchable in the bot). Comments need the discussion group linked and the bot in it, or the views reader.
* **Bots can't read history.** Collection starts when the bot is added. Owners can back-fill with a Telegram Desktop export (`/import` in the bot, JSON, ≤ 20 MB).
* Posts younger than 24 h are ignored until their reactions settle; albums count once. Results are shrunk toward "typical" when samples are small, and every answer carries a sample size and confidence.

## Layout

```
workspace/   CRM REST API, queue, delivery worker, demo workspace       (was here before)
crm/         bridge between the two + the insights and feed endpoints
tracking/    public channel watchlists: preview parser and client, stats, REST API, refresh jobs
billing/     paid plans: limits, Stars payments and refunds
i18n/        the bot's languages (Lang, Tr, plural rules); texts in resources/i18n
analytics/   pure Java: engine, report, text features, scheduling rules (unit-tested)
bot/         TelegramBot, BotRegistration, UpdateMapper/Router, BotApi (all Telegram calls)
bot/ui, bot/screen, bot/flow   the bot's screens and conversations
channel/ post/ user/ settings/ scheduler/   entities, services, background jobs
```

Telegram library types appear only in `BotApi`, `UpdateMapper`, `TelegramBot`, `BotRegistration`, `CrmBridge.observe` and `workspace/LiveTelegramGateway`.

## Notes

* **The original source archive contained a hard-coded bot token. Revoke it in @BotFather** and use a new one via `TELEGRAM_BOT_TOKEN`. The old token remains in the archive and git history.
* Migration `V4__tracking.sql` adds the tracking tables and `users.language`.
* Migration `V3__channel_analytics.sql` adds the analytics tables and extends `users`. It is written to run on both PostgreSQL and H2 (one `ADD COLUMN` per statement; no `TEXT` columns, which H2 maps to CLOB).
* The sample `/random` command and its "Get random number" keyboard were removed; `/start` now opens the analytics bot's welcome screen.
* Lombok is declared as an annotation processor (needed on JDK 23+). After pulling, run `mvn clean test`.
