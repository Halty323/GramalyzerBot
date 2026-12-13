package com.halty.gramalyzerbot.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.halty.gramalyzerbot.views.PostViews;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static com.halty.gramalyzerbot.workspace.Models.*;

@Service
public class WorkspaceService {
    public static class Problem extends RuntimeException {public final int status; public Problem(int status, String message) {super(message); this.status=status;}}
    private final WorkspaceStore store; private final WorkspaceMedia files; private final ObjectMapper mapper; private final ApplicationEventPublisher events; private final boolean demo; private final boolean botEnabled;
    private final ObjectProvider<PostViews> views;
    public WorkspaceService(WorkspaceStore store, WorkspaceMedia files, ObjectMapper mapper, ApplicationEventPublisher events, ObjectProvider<PostViews> views, @Value("${gramalyzer.demo:false}") boolean demo, @Value("${telegram.bot.enabled:false}") boolean botEnabled) {this.store=store; this.files=files; this.mapper=mapper; this.events=events; this.views=views; this.demo=demo; this.botEnabled=botEnabled&&!demo;}
    public Workspace workspace() {
        List<Channel> channels = store.channels(); List<Post> posts = store.posts();
        PostViews pv = demo ? null : views.getIfAvailable();
        if (pv == null) return new Workspace(channels, withViews(null, channels, posts), demo, store.history(), botEnabled, demo ? demoViews(channels, posts) : Map.of());
        return new Workspace(channels, withViews(pv, channels, posts), demo, store.history(), botEnabled, liveViews(pv, channels));
    }
    /**
     * Published posts get the views, forwards, reactions and comments the bot last read for their Telegram message;
     * everything else has no views yet (null), so the website shows "not known" instead of a made-up 0. Every post gets
     * the picture a post list shows next to it. Without the bot's readings (pv null) only pictures are added, and the
     * demo's sample posts get sample comment counts.
     */
    private List<Post> withViews(PostViews pv, List<Channel> channels, List<Post> posts) {
        Map<String, Map<Long, PostViews.Counters>> byChannel = new HashMap<>();
        if (pv != null) for (Channel c : channels) {
            if (c.telegramChatId() == null) continue;
            List<Long> ids = posts.stream().filter(p -> p.channelId().equals(c.id()) && p.telegramMessageId() != null).map(Post::telegramMessageId).toList();
            if (!ids.isEmpty()) byChannel.put(c.id(), pv.of(c.telegramChatId(), ids));
        }
        List<Post> out = new ArrayList<>(posts.size());
        for (Post p : posts) {
            PostViews.Counters k = p.telegramMessageId() == null ? null : byChannel.getOrDefault(p.channelId(), Map.of()).get(p.telegramMessageId());
            if (pv == null) {
                Long comments = demo && "published".equals(p.status()) ? Long.valueOf(Math.max(1, Math.round(p.reactions() / 9.0))) : null;
                out.add(p.withCounters(p.views(), p.reactions(), p.shares(), comments, picture(p, null)));
            } else if (k == null) out.add(p.withCounters(null, p.reactions(), null, null, picture(p, null)));
            else out.add(p.withCounters(k.views() == null ? null : k.views().longValue(), Math.max(p.reactions(), k.reactions()), k.forwards() == null ? null : k.forwards().longValue(),
                    k.comments() == null ? null : k.comments().longValue(), picture(p, k.picture())));
        }
        return out;
    }
    /**
     * An uploaded picture shows as it is; a post in Telegram shows its picture through /api/posts/{id}/picture (see
     * {@link PostPictures}); an uploaded video has nothing to show until it is out.
     */
    static PostPicture picture(Post p, PostViews.Picture seen) {
        boolean out = "published".equals(p.status()) && p.telegramMessageId() != null;
        String fromTelegram = "/api/posts/" + p.id() + "/picture";
        if (!p.media().isEmpty()) {
            MediaRef first = p.media().get(0);
            boolean photo = "photo".equals(first.kind());
            return new PostPicture(photo ? "/api/media/" + first.id() : out ? fromTelegram : null, !photo, p.media().size());
        }
        return seen == null || !out ? null : new PostPicture(fromTelegram, seen.video(), seen.count());
    }
    private static Map<String, ChannelViews> liveViews(PostViews pv, List<Channel> channels) {
        Map<String, ChannelViews> out = new LinkedHashMap<>();
        for (Channel c : channels) {
            ChannelViews v = c.telegramChatId() == null ? null : pv.summary(c.telegramChatId());
            out.put(c.id(), v != null ? v : new ChannelViews("none", null, null, null, null, 0, 0));
        }
        return out;
    }
    /** The sample workspace's numbers, from its sample posts. */
    private static Map<String, ChannelViews> demoViews(List<Channel> channels, List<Post> posts) {
        Map<String, ChannelViews> out = new LinkedHashMap<>();
        for (Channel c : channels) {
            List<Post> mine = posts.stream().filter(p -> p.channelId().equals(c.id()) && "published".equals(p.status()) && p.views() != null).toList();
            long total = mine.stream().mapToLong(Post::views).sum(), reactions = mine.stream().mapToLong(Post::reactions).sum();
            Long avg = mine.isEmpty() ? null : Math.round(total / (double) mine.size());
            out.put(c.id(), new ChannelViews("demo", avg, avg == null || c.subscribers() <= 0 ? null : Math.round(avg * 10000.0 / c.subscribers()) / 100.0,
                    total == 0 ? null : Math.round(reactions * 10000.0 / total) / 100.0, mine.isEmpty() ? null : total, mine.size(), mine.size()));
        }
        return out;
    }
    public Channel channel(String id) {return store.channel(id).orElseThrow(() -> new Problem(404,"Channel not found."));}
    public Optional<Channel> byTelegramChat(long chatId) {return store.telegramChannel(chatId);}
    public Post post(String id) {return store.post(id).orElseThrow(() -> new Problem(404,"Post not found."));}
    public synchronized Channel settings(String id, ObjectNode input) {
        Channel c = channel(id);
        Set<String> allowed = Set.of("paused", "timezone", "notifications", "autoDelete", "signature");
        input.fieldNames().forEachRemaining(key -> {if (!allowed.contains(key)) throw new Problem(400,"Unknown channel setting: " + key);});
        for (String key : List.of("paused","notifications","autoDelete")) if (input.has(key) && !input.get(key).isBoolean()) throw new Problem(400,"Expected a boolean for " + key);
        if (input.has("timezone")) {try {if (!input.get("timezone").isTextual()) throw new Exception(); ZoneId.of(input.get("timezone").asText());} catch(Exception e) {throw new Problem(400,"Invalid timezone.");}}
        if (input.has("signature") && (!input.get("signature").isTextual() || input.get("signature").asText().length()>200)) throw new Problem(400,"Signature must be at most 200 characters.");
        ObjectNode data = mapper.valueToTree(c); data.setAll(input);
        Channel saved = store.saveChannel(mapper.convertValue(data, Channel.class));
        if (!saved.timezone().equals(c.timezone())) events.publishEvent(new WorkspaceEvents.TimezoneChanged(saved.id(), saved.telegramChatId(), saved.timezone()));
        return saved;
    }
    public Post save(String id, PostInput input) {
        Channel c = channel(input.channelId());
        if ("scheduled".equals(input.status()) && !input.scheduledAt().isAfter(Instant.now())) throw new Problem(400,"Choose a future date for a scheduled post.");
        Post previous = id == null ? null : post(id);
        if (previous != null && "published".equals(previous.status())) throw new Problem(409,"Published posts cannot be changed here.");
        List<MediaRef> media = input.media() != null ? checkedMedia(input.media()) : previous == null ? List.of() : previous.media();
        List<LinkButton> buttons = input.buttons() != null ? checkedButtons(input.buttons()) : previous == null ? List.of() : previous.buttons();
        boolean silent = input.silent() != null ? input.silent() : previous != null && previous.silent();
        boolean pin = input.pin() != null ? input.pin() : previous != null && previous.pin();
        List<Integer> repostOf = input.repostOf() != null ? input.repostOf() : previous == null ? List.of() : previous.repostOf();
        String body = input.body().trim();
        if (!repostOf.isEmpty() && (!media.isEmpty() || !buttons.isEmpty())) throw new Problem(400,"A repost is sent exactly as it was posted, so it can't get new pictures or buttons.");
        if (body.isEmpty() && media.isEmpty() && repostOf.isEmpty()) throw new Problem(400,"Write a message or add a picture or video.");
        int length = body.length() + (c.signature().isBlank() ? 0 : c.signature().length() + 2);
        if (repostOf.isEmpty() && media.isEmpty() && length > 4096) throw new Problem(400,"Message and channel signature together must fit in 4096 characters.");
        if (!media.isEmpty() && length > 1024) throw new Problem(400,"With pictures or a video, Telegram allows captions of up to 1024 characters, signature included.");
        if (media.size() > 1 && !buttons.isEmpty()) throw new Problem(400,"Telegram can't put buttons under an album. Keep one picture or video, or remove the buttons.");
        if (media.size() > 1 && media.stream().anyMatch(m -> "animation".equals(m.kind()))) throw new Problem(400,"A GIF can't be part of an album. Post it on its own.");
        Post p = new Post(id == null ? UUID.randomUUID().toString() : id, input.channelId(), input.title().trim(), body, input.status(), input.scheduledAt(), null, 0, null, input.category() == null ? "Community" : input.category(), "pending", null, null, media, buttons, silent, pin, repostOf);
        return id == null ? store.insert(p) : store.update(p);
    }
    /** Uploaded files as stored (their kind and name come from the upload, not from what the client says). */
    private List<MediaRef> checkedMedia(List<MediaRef> media) {
        if (media.size() > 10) throw new Problem(400,"A post can have up to 10 pictures or videos.");
        List<MediaRef> out = new ArrayList<>();
        for (MediaRef m : media) out.add(files.ref(m.id()).orElseThrow(() -> new Problem(400,"An attached file is no longer available. Add it again.")));
        if (out.stream().map(MediaRef::id).distinct().count() < out.size()) throw new Problem(400,"The same file is attached twice.");
        return out;
    }
    private static List<LinkButton> checkedButtons(List<LinkButton> buttons) {
        if (buttons.size() > 8) throw new Problem(400,"A post can have up to 8 buttons.");
        List<LinkButton> out = new ArrayList<>();
        for (LinkButton b : buttons) {
            String text = b.text().strip(), url = b.url().strip();
            if (text.isEmpty() || text.length() > 40) throw new Problem(400,"Button labels need 1 to 40 characters.");
            if (!url.matches("(?i)(https?://|tg://)[^\\s]+")) throw new Problem(400,"Button links must start with https:// or tg://.");
            out.add(new LinkButton(text, url));
        }
        return out;
    }
    public void delete(String id) {Post p = post(id); if ("published".equals(p.status()) || !store.delete(id)) throw new Problem(409,"This post is published or its delivery needs a review.");}
    public synchronized Channel registerChannel(long chatId, String title, String username, boolean canPost) {
        Channel previous = store.telegramChannel(chatId).orElse(null);
        Channel c = new Channel(previous == null ? UUID.randomUUID().toString() : previous.id(), title,
            username == null ? "" : "@" + username, title.substring(0, Math.min(2, title.length())), "purple",
            previous == null ? 0 : previous.subscribers(), 0, 0, 0, "Connected through GramalyzerBot",
            !canPost || previous != null && previous.paused(), previous == null ? "Europe/Berlin" : previous.timezone(),
            previous == null || previous.notifications(), previous != null && previous.autoDelete(), previous == null ? "" : previous.signature(), chatId);
        return store.saveChannel(c);
    }
    /** Latest member count from Telegram, for a channel the CRM knows. */
    public void recordSubscribers(long chatId, long count) {store.telegramChannel(chatId).ifPresent(c -> store.recordSubscribers(c.id(), count));}
    /** Latest reaction total of one channel message. */
    public void recordReactions(long chatId, long messageId, long reactions) {store.telegramChannel(chatId).ifPresent(c -> store.recordReactions(c.id(), messageId, reactions));}
    public void channelPost(long chatId, int messageId, String text, long timestamp) {channelPost(chatId, messageId, text, timestamp, null, false);}
    /**
     * A post that appeared in (or was edited in) a channel the CRM knows. An album arrives as one message per picture, and
     * only one of them carries the caption: it is kept as one post, under the album's id, with whichever caption it has.
     * An edit changes the text of the post it belongs to; one the CRM never saw is left alone.
     */
    public void channelPost(long chatId, int messageId, String text, long timestamp, String album, boolean edited) {
        Channel c = store.telegramChannel(chatId).orElse(null); if (c == null) return;
        String caption = text == null || text.isBlank() ? null : text;
        String id = album == null ? "telegram:"+chatId+":"+messageId : "telegram:"+chatId+":album:"+album;
        Optional<Post> known = store.post(id);
        if (known.isEmpty() && album == null) known = store.byTelegramMessage(c.id(), messageId).stream().findFirst();
        if (known.isPresent()) {
            Post p = known.get();
            boolean ours = p.id().startsWith("telegram:");
            // an album item without a caption says nothing new; an edit, or the caption arriving with a later item, does
            if (caption == null ? !edited || album != null : !edited && !MEDIA.equals(p.body())) return;
            String body = caption == null ? MEDIA : caption;
            if (body.equals(p.body())) return;
            store.replace(p.withText(ours ? title(body) : p.title(), body));
            return;
        }
        if (edited || store.hasReceipt(c.id(),messageId)) return;
        String body = caption == null ? MEDIA : caption;
        try {store.insert(new Post(id, c.id(), title(body), body, "published", Instant.ofEpochSecond(timestamp), null, 0, null, "Telegram", "sent", (long) messageId, null));}
        catch(org.springframework.dao.DuplicateKeyException ignored) {/* A delivery receipt or repeated update already recorded the post. */}
    }
    /** What a post without text (a picture, a video) is called in the post list. */
    private static final String MEDIA = "Media post";
    private static String title(String body) {return body.substring(0, Math.min(100, body.length()));}
}
