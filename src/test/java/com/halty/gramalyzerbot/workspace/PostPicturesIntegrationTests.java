package com.halty.gramalyzerbot.workspace;

import com.halty.gramalyzerbot.analytics.PostKind;
import com.halty.gramalyzerbot.bot.BotApi;
import com.halty.gramalyzerbot.bot.event.Events;
import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.ChannelRepository;
import com.halty.gramalyzerbot.channel.ChannelService;
import com.halty.gramalyzerbot.post.Post;
import com.halty.gramalyzerbot.post.PostRepository;
import com.halty.gramalyzerbot.post.PostService;
import com.halty.gramalyzerbot.post.PostSource;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The pictures and comment counts the post list shows: each post in Telegram gets its own picture through
 * /api/posts/{id}/picture (the bot's kept file first, the views reader when the bot never kept one), albums say how
 * many pictures they have, and comments are only counted where a channel can have them.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:postpictures;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "gramalyzer.demo=false", "gramalyzer.api-token=test-only-workspace-token", "telegram.bot.enabled=false",
        "gramalyzer.tracking.refresh-enabled=false"})
@AutoConfigureMockMvc
class PostPicturesIntegrationTests {

    static final long CHAT = -1009100000001L;
    static final String AUTH = "Bearer test-only-workspace-token";
    static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1, 2, 3};
    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10};

    /** A views reader that has a picture of message 21 only, like views-reader/reader.py's /thumb. */
    static final AtomicInteger thumbs = new AtomicInteger();
    static final HttpServer reader = start();

    static HttpServer start() {
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/thumb", ex -> {
                thumbs.incrementAndGet();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Matcher id = Pattern.compile("\"messageId\":(\\d+)").matcher(body);
                boolean has = id.find() && id.group(1).equals("21");
                byte[] bytes = has ? PNG : "{\"error\":\"no_picture\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", has ? "image/jpeg" : "application/json");
                ex.sendResponseHeaders(has ? 200 : 404, bytes.length);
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

    @Autowired MockMvc http;
    @Autowired WorkspaceService workspace;
    @Autowired WorkspaceStore store;
    @Autowired ChannelService channels;
    @Autowired ChannelRepository channelRepo;
    @Autowired PostRepository posts;
    @Autowired PostService postService;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean TelegramGateway gateway;
    @MockitoBean BotApi bot;

    private final long ts = Instant.now().minusSeconds(86400).getEpochSecond();
    private Channel ch;

    @BeforeEach
    void reset() throws Exception {
        for (String table : new String[]{"posts", "subscriber_snapshots", "audit_log", "channel_members", "channels", "users", "workspace_media", "workspace_posts", "workspace_channels"})
            jdbc.update("DELETE FROM " + table);
        thumbs.set(0);
        ch = channels.register(CHAT, "Picture Club", null, 1500);
        workspace.registerChannel(CHAT, "Picture Club", null, true);
        when(gateway.download(anyString())).thenThrow(new IllegalStateException("unknown file"));
    }

    private Post post(int messageId, PostKind kind, String pictureFileId, String album, int reactions, int comments) {
        Post p = new Post();
        p.setChannelId(ch.getId());
        p.setMessageId(messageId);
        p.setPostedAt(Instant.ofEpochSecond(ts).plusSeconds(messageId));
        p.setKind(kind);
        p.setBody("Post " + messageId);
        p.setPictureFileId(pictureFileId);
        p.setMediaGroupId(album);
        p.setReactions(reactions);
        p.setComments(comments);
        p.setViews(100 * messageId);
        p.setSource(PostSource.LIVE);
        return posts.save(p);
    }

    private Models.Post listed(String id) {
        return workspace.workspace().posts().stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow();
    }

    private static String id(int messageId) { return "telegram:" + CHAT + ":" + messageId; }

    @Test
    void aPhotoPostShowsItsOwnPictureFromTheBot() throws Exception {
        workspace.channelPost(CHAT, 5, "Sunset over the bay", ts);
        post(5, PostKind.PHOTO, "photo-5", null, 7, 0);
        doReturn(JPEG).when(gateway).download("photo-5");

        Models.Post p = listed(id(5));
        assertEquals(new Models.PostPicture("/api/posts/" + id(5) + "/picture", false, 1), p.picture());
        assertNull(p.comments(), "a channel without a discussion group has no comments to count");
        assertEquals(7, p.reactions());

        http.perform(get(p.picture().url()).header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andExpect(header().string("Cache-Control", "private, max-age=86400"))
                .andExpect(content().bytes(JPEG));
        http.perform(get(p.picture().url()).header("Authorization", AUTH)).andExpect(status().isOk());
        verify(gateway, times(1)).download("photo-5");
        assertEquals(0, thumbs.get(), "the reader isn't asked when the bot has the picture");
        http.perform(get(p.picture().url())).andExpect(status().isUnauthorized());
    }

    @Test
    void anAlbumSaysHowManyPicturesItHasAndCountsEveryItemsComments() {
        Channel c = channelRepo.findById(ch.getId()).orElseThrow();
        c.setDiscussionChatId(-1009100000099L);
        channelRepo.save(c);
        workspace.channelPost(CHAT, 10, "Trip", ts, "G1", false);
        post(10, PostKind.VIDEO, "frame-10", "G1", 3, 2);
        post(11, PostKind.PHOTO, "photo-11", "G1", 1, 0);
        post(12, PostKind.PHOTO, "photo-12", "G1", 0, 1);
        workspace.channelPost(CHAT, 13, "Just words", ts);
        post(13, PostKind.TEXT, null, null, 2, 0);

        Models.Post album = listed("telegram:" + CHAT + ":album:G1");
        assertEquals(new Models.PostPicture("/api/posts/telegram:" + CHAT + ":album:G1/picture", true, 3), album.picture(),
                "an album opening with a video shows a play mark and its three items");
        assertEquals(3L, album.comments());
        assertEquals(4, album.reactions());

        Models.Post text = listed(id(13));
        assertNull(text.picture());
        assertEquals(0L, text.comments(), "a channel with a discussion group shows 0 comments, not unknown");
    }

    @Test
    void theViewsReaderFillsInForPostsFromBeforeTheBotKeptPictures() throws Exception {
        workspace.channelPost(CHAT, 21, "Old photo", ts);
        post(21, PostKind.PHOTO, null, null, 0, 0);
        workspace.channelPost(CHAT, 22, "Old video", ts);
        post(22, PostKind.VIDEO, null, null, 0, 0);

        assertEquals(new Models.PostPicture("/api/posts/" + id(21) + "/picture", false, 1), listed(id(21)).picture());
        http.perform(get("/api/posts/" + id(21) + "/picture").header("Authorization", AUTH))
                .andExpect(status().isOk()).andExpect(content().contentType("image/png")).andExpect(content().bytes(PNG));
        http.perform(get("/api/posts/" + id(22) + "/picture").header("Authorization", AUTH)).andExpect(status().isNotFound());
        http.perform(get("/api/posts/" + id(22) + "/picture").header("Authorization", AUTH)).andExpect(status().isNotFound());
        assertEquals(2, thumbs.get(), "a missing picture is remembered for a while instead of asked for again");
        http.perform(get("/api/posts/nothing-here/picture").header("Authorization", AUTH)).andExpect(status().isNotFound());
        verify(gateway, never()).download(anyString());
    }

    @Test
    void uploadedMediaShowsAsItIsAndAnUnsentVideoHasNoPictureYet() {
        Models.Channel crm = store.telegramChannel(CHAT).orElseThrow();
        Instant later = Instant.now().plusSeconds(3600);
        store.insert(new Models.Post("with-photo", crm.id(), "Photo", "Photo", "scheduled", later, null, 0, null, "Community", "pending", null, null,
                List.of(new Models.MediaRef("m1", "photo", "a.jpg"), new Models.MediaRef("m2", "video", "b.mp4")), List.of(), false, false, List.of()));
        store.insert(new Models.Post("with-video", crm.id(), "Video", "Video", "draft", later, null, 0, null, "Community", "pending", null, null,
                List.of(new Models.MediaRef("m3", "video", "c.mp4")), List.of(), false, false, List.of()));

        assertEquals(new Models.PostPicture("/api/media/m1", false, 2), listed("with-photo").picture());
        assertEquals(new Models.PostPicture(null, true, 1), listed("with-video").picture());
        assertNull(listed("with-video").comments());
    }

    @Test
    void theBotKeepsThePictureOfEachPostItSeesAndAnEditCanChangeIt() {
        Instant at = Instant.ofEpochSecond(ts);
        postService.onChannelPost(new Events.ChannelPost(CHAT, 30, at, false, PostKind.PHOTO, "New photo", false, null, "photo-30"));
        postService.onChannelPost(new Events.ChannelPost(CHAT, 31, at, false, PostKind.TEXT, "Words", false, null, null));
        assertEquals("photo-30", posts.findByChannelIdAndMessageId(ch.getId(), 30).orElseThrow().getPictureFileId());
        assertNull(posts.findByChannelIdAndMessageId(ch.getId(), 31).orElseThrow().getPictureFileId());
        postService.onChannelPost(new Events.ChannelPost(CHAT, 30, at, true, PostKind.PHOTO, "New photo", false, null, "photo-30b"));
        assertEquals("photo-30b", posts.findByChannelIdAndMessageId(ch.getId(), 30).orElseThrow().getPictureFileId());
    }
}
