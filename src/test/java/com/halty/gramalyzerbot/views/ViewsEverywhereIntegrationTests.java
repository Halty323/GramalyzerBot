package com.halty.gramalyzerbot.views;

import com.halty.gramalyzerbot.analytics.PostKind;
import com.halty.gramalyzerbot.bot.BotApi;
import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.ChannelRepository;
import com.halty.gramalyzerbot.channel.ChannelService;
import com.halty.gramalyzerbot.channel.SettingsService;
import com.halty.gramalyzerbot.crm.FeedService;
import com.halty.gramalyzerbot.growth.GrowthService;
import com.halty.gramalyzerbot.post.AnalysisService;
import com.halty.gramalyzerbot.post.Post;
import com.halty.gramalyzerbot.post.PostRepository;
import com.halty.gramalyzerbot.post.PostSource;
import com.halty.gramalyzerbot.tracking.PreviewClient;
import com.halty.gramalyzerbot.tracking.PreviewRead;
import com.halty.gramalyzerbot.tracking.PreviewParser.PreviewPost;
import com.halty.gramalyzerbot.workspace.Models;
import com.halty.gramalyzerbot.workspace.WorkspaceService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Views for every kind of own channel: a private one through the views reader (faked here as a tiny HTTP server that
 * answers like views-reader/reader.py), a public one through its web preview when the reader can't help, and the
 * readings showing up in the website's post list, the feed, the insights and growth.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:viewsall;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "gramalyzer.demo=false", "gramalyzer.api-token=test-only-workspace-token", "telegram.bot.enabled=false",
        "gramalyzer.tracking.refresh-enabled=false", "gramalyzer.views.page-pause=PT0S"})
class ViewsEverywhereIntegrationTests {

    static final long PRIVATE_CHAT = -1009000000001L, PUBLIC_CHAT = -1009000000002L;

    /** What the fake reader answers: "ok" (every asked id, views = id × 100), "not_ready" (no API ID) or "no_access". */
    static final AtomicReference<String> mode = new AtomicReference<>("ok");
    static final AtomicInteger calls = new AtomicInteger();
    static final HttpServer reader = start();

    static HttpServer start() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/views", ex -> {
                calls.incrementAndGet();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String answer;
                int status = switch (mode.get()) { case "not_ready" -> 503; case "no_access" -> 403; default -> 200; };
                if (status == 200) {
                    Matcher ids = Pattern.compile("\"messageIds\":\\[([0-9,]*)]").matcher(body);
                    List<String> posts = new ArrayList<>();
                    if (ids.find() && !ids.group(1).isEmpty())
                        for (String id : ids.group(1).split(","))
                            posts.add("\"" + id + "\":{\"views\":" + Integer.parseInt(id) * 100 + ",\"forwards\":" + id + ",\"replies\":null,\"reactions\":null}");
                    answer = "{\"posts\":{" + String.join(",", posts) + "},\"missing\":[],\"via\":\"bot\"}";
                } else {
                    answer = "{\"error\":\"" + mode.get() + "\",\"reason\":\"test\"}";
                }
                byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
            });
            s.createContext("/health", ex -> {
                byte[] bytes = "{\"ready\":true,\"bot\":\"test_bot\",\"user\":null,\"reason\":null}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
            });
            s.start();
            return s;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stop() { reader.stop(0); }

    @DynamicPropertySource
    static void readerUrl(DynamicPropertyRegistry r) { r.add("gramalyzer.views.reader-url", () -> "http://127.0.0.1:" + reader.getAddress().getPort()); }

    @Autowired ViewCollector collector;
    @Autowired MtprotoViews mtproto;
    @Autowired ChannelService channels;
    @Autowired ChannelRepository channelRepo;
    @Autowired PostRepository posts;
    @Autowired WorkspaceService workspace;
    @Autowired FeedService feed;
    @Autowired AnalysisService analysis;
    @Autowired GrowthService growth;
    @Autowired ViewSpeedService speed;
    @Autowired ApplicationEventPublisher events;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BotApi bot;
    @MockitoBean PreviewClient preview;

    private final Instant now = Instant.now();

    @BeforeEach
    void reset() {
        for (String table : new String[]{"posts", "subscriber_snapshots", "audit_log", "channel_members", "channels", "users", "workspace_posts", "workspace_channels"})
            jdbc.update("DELETE FROM " + table);
        mode.set("ok");
        calls.set(0);
    }

    private Post post(Channel ch, int messageId, Instant at) {
        Post p = new Post();
        p.setChannelId(ch.getId());
        p.setMessageId(messageId);
        p.setPostedAt(at);
        p.setKind(PostKind.TEXT);
        p.setBody("Post " + messageId);
        p.setReactions(5);
        p.setSource(PostSource.LIVE);
        return posts.save(p);
    }

    private Post reload(Post p) { return posts.findById(p.getId()).orElseThrow(); }

    private Channel reload(Channel ch) { return channelRepo.findById(ch.getId()).orElseThrow(); }

    @Test
    void aPrivateChannelGetsExactViewsAndForwardsThroughTheReader() {
        Channel ch = channels.register(PRIVATE_CHAT, "Secret Club", null, 2000);
        Post old = post(ch, 3, now.minus(Duration.ofDays(3)));
        Post fresh = post(ch, 4, now.minus(Duration.ofMinutes(70)));
        assertFalse(SettingsService.viewsKnown(ch), "a private channel's views are unknown before the first reading");

        ViewCollector.Outcome out = collector.collect(ch, ViewCollector.Scope.FULL, now);

        assertEquals(new ViewCollector.Outcome("telegram", 2), out);
        assertEquals(300, reload(old).getViews());
        assertEquals(3, reload(old).getForwards());
        assertEquals(400, reload(fresh).getViews());
        assertNotNull(reload(fresh).getViews1h(), "the one-hour mark is filled from a reading ten minutes after it");
        Channel after = reload(ch);
        assertEquals("telegram", after.getViewsSource());
        assertNotNull(after.getViewsFullAt());
        assertTrue(SettingsService.viewsKnown(after), "the Views metric can be picked once the reader works");
        assertTrue(speed.report(after).available());
        assertEquals("telegram", speed.report(after).source());
        assertNotNull(analysis.samples(after).stream().filter(s -> s.messageId() == 3).findFirst().orElseThrow().views(),
                "the analysis counts views a day after posting");
    }

    @Test
    void viewsNeverGoDownWhenARoundedReadingFollowsAnExactOne() {
        Channel ch = channels.register(PRIVATE_CHAT, "Secret Club", null, 2000);
        Post p = post(ch, 12, now.minus(Duration.ofDays(3)));
        collector.collect(ch, ViewCollector.Scope.FULL, now);
        assertEquals(1200, reload(p).getViews());
        speed.recordCounters(ch, java.util.Map.of(12, ViewCounters.views(1100)), now);
        assertEquals(1200, reload(p).getViews());
    }

    @Test
    void withoutTheReaderAPrivateChannelSaysSoAndAPublicOneUsesItsPage() throws IOException {
        mode.set("not_ready");
        Channel hidden = channels.register(PRIVATE_CHAT, "Secret Club", null, 2000);
        post(hidden, 3, now.minus(Duration.ofDays(3)));
        assertEquals("none", collector.collect(hidden, ViewCollector.Scope.RECENT, now).source());
        assertEquals("none", reload(hidden).getViewsSource());
        assertFalse(speed.report(reload(hidden)).available());

        mode.set("no_access");
        Channel open = channels.register(PUBLIC_CHAT, "Open Club", "openclub", 2000);
        Post p = post(open, 7, now.minus(Duration.ofDays(2)));
        when(preview.preview(eq("openclub"), any())).thenReturn(new PreviewClient.Page(200, "https://t.me/s/openclub", page("openclub", 7, "1.5K")));
        assertEquals(new ViewCollector.Outcome("preview", 1), collector.collect(open, ViewCollector.Scope.RECENT, now));
        assertEquals(1500, reload(p).getViews());
        assertNull(reload(p).getForwards(), "the public page has no forward counts");
    }

    @Test
    void readingAPublicPageAnywhereKeepsTheOwnChannelsViews() {
        Channel open = channels.register(PUBLIC_CHAT, "Open Club", "openclub", 2000);
        Post p = post(open, 7, now.minus(Duration.ofDays(2)));
        events.publishEvent(new PreviewRead("OpenClub", List.of(new PreviewPost(7, p.getPostedAt(), "text", "Post 7", 880, 0, null, null, false, null, false, List.of()))));
        assertEquals(880, reload(p).getViews());
        assertEquals("preview", reload(open).getViewsSource());
    }

    @Test
    void theWebsiteListFeedInsightsAndGrowthShowTheViews() {
        Channel ch = channels.register(PRIVATE_CHAT, "Secret Club", null, 2000);
        Models.Channel crm = workspace.registerChannel(PRIVATE_CHAT, "Secret Club", null, true);
        long ts = now.minus(Duration.ofDays(2)).getEpochSecond();
        workspace.channelPost(PRIVATE_CHAT, 5, "Hello readers", ts);
        workspace.channelPost(PRIVATE_CHAT, 6, "Not read yet", ts);
        post(ch, 5, Instant.ofEpochSecond(ts));
        post(ch, 6, Instant.ofEpochSecond(ts).plusSeconds(60));
        collector.collect(ch, ViewCollector.Scope.FULL, now);
        posts.findByChannelIdAndMessageId(ch.getId(), 6).ifPresent(p -> { p.setViews(null); posts.save(p); });

        Models.Workspace w = workspace.workspace();
        Models.Post five = w.posts().stream().filter(p -> Long.valueOf(5).equals(p.telegramMessageId())).findFirst().orElseThrow();
        Models.Post six = w.posts().stream().filter(p -> Long.valueOf(6).equals(p.telegramMessageId())).findFirst().orElseThrow();
        assertEquals(500L, five.views());
        assertEquals(5L, five.shares());
        assertNull(six.views(), "a post without a reading has unknown views, not 0");
        Models.ChannelViews v = w.views().get(crm.id());
        assertEquals("telegram", v.source());
        assertEquals(500L, v.avgViews());
        assertEquals(25.0, v.err(), "500 views from 2000 subscribers is a 25% reach");
        assertEquals(1.0, v.er(), "5 reactions per 500 views");

        FeedService.Feed f = feed.forChannel(crm.id(), ZoneOffset.UTC);
        assertEquals("bot", f.source());
        assertEquals(500, f.posts().stream().filter(p -> Integer.valueOf(5).equals(p.messageId())).findFirst().orElseThrow().views());

        GrowthService.Report g = growth.report(ch, 30);
        assertTrue(java.util.stream.Stream.concat(g.gainers().stream(), g.losers().stream()).allMatch(e -> e.views() != null || e.messageId() == 6),
                "growth lists each post's views next to its joins and leaves");
    }

    /** A t.me/s page with one post. */
    private static String page(String username, int messageId, String views) {
        return """
                <html><head><meta property="og:title" content="Open Club"></head><body>
                <div class="tgme_channel_info"><div class="tgme_channel_info_header_title"><span>Open Club</span></div>
                <div class="tgme_channel_info_counter"><span class="counter_value">2K</span><span class="counter_type">subscribers</span></div></div>
                <div class="tgme_widget_message_wrap"><div class="tgme_widget_message" data-post="%s/%d">
                <div class="tgme_widget_message_text">Post %d</div>
                <div class="tgme_widget_message_footer"><span class="tgme_widget_message_views">%s</span>
                <a class="tgme_widget_message_date"><time datetime="2026-12-10T10:00:00+00:00">10:00</time></a></div></div></div>
                </body></html>""".formatted(username, messageId, messageId, views);
    }
}
