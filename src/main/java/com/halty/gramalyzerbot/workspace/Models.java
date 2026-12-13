package com.halty.gramalyzerbot.workspace;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class Models {
    private Models() {}
    public record Channel(String id, String name, String handle, String initials, String color,
                          long subscribers, double growth, long views, double engagement, String description,
                          boolean paused, String timezone, boolean notifications, boolean autoDelete, String signature,
                          Long telegramChatId) {}
    /** A picture, video or GIF uploaded for a queued post (see {@link WorkspaceMedia}). kind is photo, video or animation. */
    public record MediaRef(@NotBlank @Size(max=40) String id, @Pattern(regexp="photo|video|animation") String kind, @Size(max=120) String name) {}
    /** A link button under a post. */
    public record LinkButton(@NotBlank @Size(max=40) String text, @NotBlank @Size(max=500) String url) {}
    /**
     * media: up to 10 pictures/videos (2+ go out as an album); buttons: link buttons under the post (not possible on albums);
     * silent: sent without a notification sound; pin: pinned in the channel once sent; repostOf: the channel's own
     * earlier message(s) to copy as they are (an evergreen repost; several for an album), body then only describes it.
     * views and shares (forwards): null while unknown – before the post is out, or for a private channel while the
     * views reader isn't set up; filled in from the bot's readings when the workspace is loaded.
     */
    public record Post(String id, String channelId, String title, String body, String status, Instant scheduledAt,
                       Long views, long reactions, Long shares, String category,
                       String deliveryState, Long telegramMessageId, String deliveryError,
                       List<MediaRef> media, List<LinkButton> buttons, boolean silent, boolean pin, List<Integer> repostOf,
                       Long comments, PostPicture picture) {
        public Post {
            media = media == null ? List.of() : List.copyOf(media);
            buttons = buttons == null ? List.of() : List.copyOf(buttons);
            repostOf = repostOf == null ? List.of() : List.copyOf(repostOf);
        }
        /** A post as it is stored; comments and picture are filled in when the workspace is loaded. */
        public Post(String id, String channelId, String title, String body, String status, Instant scheduledAt,
                    Long views, long reactions, Long shares, String category,
                    String deliveryState, Long telegramMessageId, String deliveryError,
                    List<MediaRef> media, List<LinkButton> buttons, boolean silent, boolean pin, List<Integer> repostOf) {
            this(id, channelId, title, body, status, scheduledAt, views, reactions, shares, category, deliveryState, telegramMessageId, deliveryError, media, buttons, silent, pin, repostOf, null, null);
        }
        /** A text post without media, buttons or options. */
        public Post(String id, String channelId, String title, String body, String status, Instant scheduledAt,
                    Long views, long reactions, Long shares, String category,
                    String deliveryState, Long telegramMessageId, String deliveryError) {
            this(id, channelId, title, body, status, scheduledAt, views, reactions, shares, category, deliveryState, telegramMessageId, deliveryError, List.of(), List.of(), false, false, List.of());
        }
        public Post withDelivery(String status, String deliveryState, Long telegramMessageId, String deliveryError) {
            return new Post(id, channelId, title, body, status, scheduledAt, views, reactions, shares, category, deliveryState, telegramMessageId, deliveryError, media, buttons, silent, pin, repostOf, comments, picture);
        }
        public Post withText(String title, String body) {
            return new Post(id, channelId, title, body, status, scheduledAt, views, reactions, shares, category, deliveryState, telegramMessageId, deliveryError, media, buttons, silent, pin, repostOf, comments, picture);
        }
        public Post withCounters(Long views, long reactions, Long shares, Long comments, PostPicture picture) {
            return new Post(id, channelId, title, body, status, scheduledAt, views, reactions, shares, category, deliveryState, telegramMessageId, deliveryError, media, buttons, silent, pin, repostOf, comments, picture);
        }
        public boolean repost() {return !repostOf.isEmpty();}
    }
    /**
     * The picture a post list shows next to a post. url: an address under /api (an uploaded picture, or the post's
     * picture from Telegram), null when there is nothing to show yet (an uploaded video before it goes out); video: the
     * first item is a video or GIF; count: how many pictures and videos the post has (an album has several).
     */
    public record PostPicture(String url, boolean video, int count) {}
    /** media, buttons, silent, pin and repostOf left out (null) keep what the post had, so older clients don't wipe them. */
    public record PostInput(@NotBlank String channelId, @NotBlank @Size(max=180) String title,
                            @NotNull @Size(max=4096) String body,
                            @Pattern(regexp="draft|scheduled") @NotNull String status,
                            @NotNull Instant scheduledAt, @Size(max=40) String category,
                            @Size(max=10) List<@Valid @NotNull MediaRef> media, @Size(max=8) List<@Valid @NotNull LinkButton> buttons,
                            Boolean silent, Boolean pin, @Size(max=10) List<@NotNull @Positive Integer> repostOf) {
        public PostInput(String channelId, String title, String body, String status, Instant scheduledAt, String category) {
            this(channelId, title, body, status, scheduledAt, category, null, null, null, null, null);
        }
    }
    public record History(String channelId, String date, long subscribers) {}
    /**
     * A channel's views over the last 30 days. source: telegram (exact, through the views reader), preview (public page),
     * demo, or none (private channel without the views reader; the numbers are then null). avgViews: per post, a day
     * after posting; err: reach, avgViews per 100 subscribers; er: reactions per 100 views; total: all views of those
     * posts; counted/posts: posts with views / all posts in the 30 days.
     */
    public record ChannelViews(String source, Long avgViews, Double err, Double er, Long total, int counted, int posts) {}
    public record Workspace(List<Channel> channels, List<Post> posts, boolean demo, List<History> history, boolean botEnabled,
                            Map<String, ChannelViews> views) {
        public Workspace(List<Channel> channels, List<Post> posts, boolean demo, List<History> history, boolean botEnabled) {
            this(channels, posts, demo, history, botEnabled, Map.of());
        }
    }
}
