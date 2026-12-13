package com.halty.gramalyzerbot.workspace;

import com.halty.gramalyzerbot.tracking.FeedPost;
import com.halty.gramalyzerbot.tracking.TrackedChannelRepository;
import com.halty.gramalyzerbot.tracking.TrackedPost;
import com.halty.gramalyzerbot.tracking.TrackedPostRepository;
import com.halty.gramalyzerbot.views.MtprotoViews;
import com.halty.gramalyzerbot.views.PostViews;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.*;

/**
 * The picture a post list shows next to a post that is out in Telegram, kept in memory. Asked in turn, until one has it:
 * <ol>
 *   <li>the bot, which keeps the file id of every picture it sees posted (a photo's ~320px size, a video's thumbnail);</li>
 *   <li>the channel's public web page, for a public channel (also posts from before the bot kept pictures);</li>
 *   <li>the views reader, which can read any channel it is in, private ones too.</li>
 * </ol>
 * The browser and the app only ever see our own address, /api/posts/{id}/picture.
 */
@Component
public class PostPictures {
    private static final Logger log = LoggerFactory.getLogger(PostPictures.class);
    /** type: the picture's media type; tag: an ETag for it. */
    public record Picture(byte[] bytes, String type, String tag) {}
    private record Entry(Picture picture, Instant until) {}
    static final Duration FOUND = Duration.ofHours(6), MISSING = Duration.ofMinutes(10);
    static final int KEPT = 300;

    private final WorkspaceStore store;
    private final ObjectProvider<PostViews> views;
    private final ObjectProvider<TelegramGateway> gateway;
    private final ObjectProvider<MtprotoViews> reader;
    private final TrackedChannelRepository trackedChannels;
    private final TrackedPostRepository trackedPosts;
    private final InstantSource clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Map<String, Entry> cache = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) { return size() > KEPT; }
    });

    @Autowired
    public PostPictures(WorkspaceStore store, ObjectProvider<PostViews> views, ObjectProvider<TelegramGateway> gateway, ObjectProvider<MtprotoViews> reader,
                        TrackedChannelRepository trackedChannels, TrackedPostRepository trackedPosts) {
        this(store, views, gateway, reader, trackedChannels, trackedPosts, InstantSource.system());
    }

    PostPictures(WorkspaceStore store, ObjectProvider<PostViews> views, ObjectProvider<TelegramGateway> gateway, ObjectProvider<MtprotoViews> reader,
                 TrackedChannelRepository trackedChannels, TrackedPostRepository trackedPosts, InstantSource clock) {
        this.store = store; this.views = views; this.gateway = gateway; this.reader = reader;
        this.trackedChannels = trackedChannels; this.trackedPosts = trackedPosts; this.clock = clock;
    }

    /** The picture of a workspace post that is out in Telegram; empty when it has none or none can be had right now. */
    public Optional<Picture> of(String postId) {
        Instant now = clock.instant();
        Entry cached = cache.get(postId);
        if (cached != null && now.isBefore(cached.until())) return Optional.ofNullable(cached.picture());
        Optional<Models.Post> post = store.post(postId);
        Optional<Models.Channel> channel = post.flatMap(p -> store.channel(p.channelId()));
        if (post.isEmpty() || channel.isEmpty() || post.get().telegramMessageId() == null) return Optional.empty();
        Picture found = find(channel.get(), post.get().telegramMessageId());
        cache.put(postId, new Entry(found, now.plus(found == null ? MISSING : FOUND)));
        return Optional.ofNullable(found);
    }

    private Picture find(Models.Channel c, long messageId) {
        Long chatId = c.telegramChatId();
        String username = username(c.handle());
        byte[] bytes = null;
        try {
            PostViews pv = views.getIfAvailable();
            TelegramGateway tg = gateway.getIfAvailable();
            Optional<String> fileId = pv == null || chatId == null ? Optional.empty() : pv.pictureFileId(chatId, messageId);
            if (fileId.isPresent() && tg != null) bytes = tg.download(fileId.get());
        } catch (Exception e) {
            log.debug("Bot couldn't download the picture of message {}: {}", messageId, e.getMessage());
        }
        if (bytes == null && username != null) bytes = fromPreview(username, messageId);
        if (bytes == null) {
            MtprotoViews r = reader.getIfAvailable();
            if (r != null) bytes = r.thumb(chatId, username, messageId).orElse(null);
        }
        return bytes == null || bytes.length == 0 ? null : new Picture(bytes, type(bytes), Integer.toHexString(Arrays.hashCode(bytes)));
    }

    /** The first picture the channel's public page shows for the message (stored when the page was last read). */
    private byte[] fromPreview(String username, long messageId) {
        String url = trackedChannels.findByUsername(username)
                .flatMap(ch -> trackedPosts.findAllByTrackedChannelIdAndMessageIdIn(ch.getId(), List.of((int) messageId)).stream().findFirst())
                .map(PostPictures::firstPicture).orElse(null);
        if (url == null) return null;
        try {
            HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            return res.statusCode() == 200 ? res.body() : null;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.debug("Couldn't fetch the public picture of @{}/{}: {}", username, messageId, e.getMessage());
            return null;
        }
    }

    private static String firstPicture(TrackedPost p) {
        List<FeedPost.Media> media = FeedPost.media(p.getMedia());
        String url = media.isEmpty() ? p.getMediaUrl() : media.get(0).url();
        return url != null && url.startsWith("https://") ? url : null;
    }

    static String username(String handle) {
        if (handle == null) return null;
        String s = handle.strip().replaceFirst("^@", "");
        return s.matches("[A-Za-z][A-Za-z0-9_]{3,31}") ? s.toLowerCase(Locale.ROOT) : null;
    }

    /** JPEG unless the first bytes say otherwise. */
    static String type(byte[] b) {
        if (b.length > 3 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length > 11 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if (b.length > 2 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "image/gif";
        return "image/jpeg";
    }
}
