package com.halty.gramalyzerbot.views;

import com.halty.gramalyzerbot.channel.Channel;
import com.halty.gramalyzerbot.channel.ChannelRepository;
import com.halty.gramalyzerbot.post.AnalysisService;
import com.halty.gramalyzerbot.post.Post;
import com.halty.gramalyzerbot.post.PostRepository;
import com.halty.gramalyzerbot.workspace.Models;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * The bot's view readings, for the website's post list and Overview (workspace posts are stored apart from the bot's
 * analytics posts). An album counts as its most-seen item, like in Telegram.
 */
@Component
@RequiredArgsConstructor
public class PostViews {

    static final Duration WINDOW = Duration.ofDays(30);

    private final ChannelRepository channels;
    private final PostRepository posts;

    /** One message's counters as the website shows them. */
    public record Counters(Integer views, Integer forwards, int reactions) {}

    /** Counters of the given messages of a channel, by message id; messages without a reading are left out. */
    @Transactional(readOnly = true)
    public Map<Long, Counters> of(long chatId, Collection<Long> messageIds) {
        Optional<Channel> ch = channels.findByTelegramChatId(chatId);
        if (ch.isEmpty() || messageIds.isEmpty()) return Map.of();
        List<Post> found = posts.findAllByChannelIdAndMessageIdIn(ch.get().getId(), messageIds.stream().map(Long::intValue).toList());
        Set<String> groups = new HashSet<>();
        for (Post p : found) if (p.getMediaGroupId() != null) groups.add(p.getMediaGroupId());
        Map<String, List<Post>> albums = new HashMap<>();
        if (!groups.isEmpty())
            for (Post p : posts.findAllByChannelIdAndMediaGroupIdIn(ch.get().getId(), groups))
                albums.computeIfAbsent(p.getMediaGroupId(), k -> new ArrayList<>()).add(p);
        Map<Long, Counters> out = new HashMap<>();
        for (Post p : found) {
            List<Post> items = p.getMediaGroupId() == null ? List.of(p) : albums.getOrDefault(p.getMediaGroupId(), List.of(p));
            Integer views = items.stream().map(Post::getViews).filter(Objects::nonNull).max(Integer::compare).orElse(null);
            Integer forwards = items.stream().map(Post::getForwards).filter(Objects::nonNull).max(Integer::compare).orElse(null);
            if (views == null && forwards == null) continue;
            out.put((long) p.getMessageId(), new Counters(views, forwards, items.stream().mapToInt(Post::getReactions).sum()));
        }
        return out;
    }

    /** The channel's views over the last 30 days (see {@link Models.ChannelViews}); null when the bot doesn't know the channel. */
    @Transactional(readOnly = true)
    public Models.ChannelViews summary(long chatId) {
        Optional<Channel> found = channels.findByTelegramChatId(chatId);
        if (found.isEmpty()) return null;
        Channel ch = found.get();
        Instant now = Instant.now();
        List<Post> recent = posts.findAllByChannelIdAndPostedAtAfterOrderByPostedAtAsc(ch.getId(), now.minus(WINDOW));
        return summary(ch, recent, now);
    }

    /** Albums count once; views a day after posting where known, otherwise the latest reading. */
    public static Models.ChannelViews summary(Channel ch, List<Post> recent, Instant now) {
        Map<String, List<Post>> byPost = new LinkedHashMap<>();
        for (Post p : recent) if (!p.isExcluded()) byPost.computeIfAbsent(p.getMediaGroupId() == null ? "m" + p.getMessageId() : "g" + p.getMediaGroupId(), k -> new ArrayList<>()).add(p);
        long total = 0, reactions = 0, viewsForEr = 0, daySum = 0;
        int counted = 0, dayCounted = 0;
        for (List<Post> items : byPost.values()) {
            Integer views = items.stream().map(Post::getViews).filter(Objects::nonNull).max(Integer::compare).orElse(null);
            if (views == null) continue;
            counted++;
            total += views;
            reactions += items.stream().mapToInt(Post::getReactions).sum();
            viewsForEr += views;
            Integer day = items.stream().map(PostViews::dayViews).filter(Objects::nonNull).max(Integer::compare).orElse(null);
            if (day != null) { daySum += day; dayCounted++; }
        }
        String source = ch.isDemo() ? "demo" : ch.getViewsSource() == null ? (counted > 0 ? "preview" : "none") : ch.getViewsSource();
        if (counted == 0) return new Models.ChannelViews(source, null, null, null, null, 0, byPost.size());
        long avg = dayCounted > 0 ? Math.round(daySum / (double) dayCounted) : Math.round(total / (double) counted);
        Double err = ch.getSubscribers() == null || ch.getSubscribers() <= 0 ? null : round(avg * 100.0 / ch.getSubscribers());
        Double er = viewsForEr == 0 ? null : round(reactions * 100.0 / viewsForEr);
        return new Models.ChannelViews(source, avg, err, er, total, counted, byPost.size());
    }

    /** Views a day after posting: the 24-hour mark, or the latest reading of a post that old (as the analytics use). */
    public static Integer dayViews(Post p) { return AnalysisService.dayViewsOf(p); }

    private static double round(double v) { return Math.round(v * 100) / 100.0; }
}
